/**
 * Unit tests for [FugueGcCoordinator]. They drive the [CutFrontier] that [Quilter] publishes as a
 * [MutableStateFlow], with no real replicator.
 * Mirrors [RgaGcCoordinatorTest].
 *
 * All tests use [UnconfinedTestDispatcher] so coroutine launches are eager.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Fugue
import us.tractat.kuilt.crdt.FugueOp
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Captures applied [Patch]es and folds them into a live state flow the coordinator reads. */
private class FuguePatchSink<V>(initial: Fugue<V>) {
    val patches = mutableListOf<Patch<Fugue<V>>>()
    val stateFlow = MutableStateFlow(initial)

    fun apply(patch: Patch<Fugue<V>>) {
        patches += patch
        stateFlow.value = stateFlow.value.piece(patch.delta)
    }
}

class FugueGcCoordinatorTest {

    private val alice = ReplicaId("alice")
    private val carol = ReplicaId("carol")

    private fun vv(vararg pairs: Pair<ReplicaId, Long>): VersionVector = VersionVector.of(mapOf(*pairs))

    // ---- empty cut guard ----

    @Test
    fun doesNotFireAtEmptyCut() = runTest(UnconfinedTestDispatcher()) {
        val sink = FuguePatchSink(Fugue.empty<String>())
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        FugueGcCoordinator(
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
        val (state0, op) = Fugue.empty<String>().insertAt(alice, 0, "hello")
        val sink = FuguePatchSink(state0)
        val seqA = op.id.seq
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        FugueGcCoordinator(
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
        val (s0, opA) = Fugue.empty<String>().insertAt(alice, 0, "a")
        val (s1, _) = s0.removeAt(0)!!  // tombstone "a"
        val seqA = opA.id.seq

        val sink = FuguePatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        FugueGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqA), frontierMax = vv(alice to seqA))
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "one compaction patch expected")
        assertEquals(emptyList<String>(), sink.stateFlow.value.toList())
    }

    @Test
    fun aRemoveOfAnElementNobodyHoldsDoesNotStopCleanUp() = runTest(UnconfinedTestDispatcher()) {
        // Same dot as "a", another Lamport time: the dot is stable, and no such insert exists (#4729).
        val (s0, opA) = Fugue.empty<String>().insertAt(alice, 0, "a")
        val stray = FugueOp.Remove<String>(opA.id.copy(lamport = 99L))
        val sink = FuguePatchSink(s0)
        val stable = vv(alice to opA.id.seq)

        FugueGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = MutableStateFlow(CutFrontier(stableCut = stable, frontierMax = stable)),
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )
        sink.stateFlow.value = sink.stateFlow.value.apply(stray)
        testScheduler.advanceUntilIdle()
        assertEquals(0, sink.patches.size, "the stray remove alone gives nothing to collect")

        sink.stateFlow.value = sink.stateFlow.value.apply(FugueOp.Remove(opA.id))
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "clean-up still runs after it")
    }

    // ---- a write that has not arrived ----

    @Test
    fun collectsWhileAWriteIsOnItsWay() = runTest(UnconfinedTestDispatcher()) {
        // Carol has told of a write that is not here. "I" keeps its place, so that write stands right when it comes (#4829).
        val (s0, opI) = Fugue.empty<String>().insertAt(alice, 0, "I")
        val (s1, _) = s0.removeAt(0)!!
        val seqI = opI.id.seq

        val sink = FuguePatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        FugueGcCoordinator(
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
        // Insert "a", "b" after "a" (b is tree-child of a), remove both.
        // "a" goes although "b" hangs from it, so both go together.
        val (s0, opA) = Fugue.empty<String>().insertAt(alice, 0, "a")
        val (s1, opB) = s0.insertAt(alice, 1, "b")
        val (s2, _) = s1.removeAt(1)!!  // remove "b"
        val (s3, _) = s2.removeAt(0)!!  // remove "a"
        val seqB = opB.id.seq

        val sink = FuguePatchSink(s3)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        FugueGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqB), frontierMax = vv(alice to seqB))
        testScheduler.advanceUntilIdle()

        val finalState = sink.stateFlow.value
        assertEquals(emptyList<String>(), finalState.toList())
        assertEquals(1, sink.patches.size, "one pass takes the whole chain")
    }

    // ---- compaction patch bridges correctly ----

    @Test
    fun compactionDeltaIsMinimalFugueContainingCompactOp() = runTest(UnconfinedTestDispatcher()) {
        val (s0, opA) = Fugue.empty<String>().insertAt(alice, 0, "a")
        val (s1, _) = s0.removeAt(0)!!
        val seqA = opA.id.seq

        val sink = FuguePatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        FugueGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqA), frontierMax = vv(alice to seqA))
        testScheduler.advanceUntilIdle()

        val delta = sink.patches.single().delta
        assertEquals(emptyList<String>(), delta.toList(), "minimal Fugue with only a Compact op is empty")
        val merged = s1.piece(delta)
        assertEquals(emptyList<String>(), merged.toList())
    }

    // Lifecycle (close) tests follow the ScopedCloseable contract inherently via backgroundScope cancellation.
}
