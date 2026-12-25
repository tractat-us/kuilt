package us.tractat.kuilt.conformance.lattice.tripwire

import kotlinx.serialization.KSerializer
import us.tractat.kuilt.conformance.lattice.LatticeOp
import us.tractat.kuilt.conformance.lattice.OpKind
import us.tractat.kuilt.crdt.PNCounter
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/** The constructor shape the harness had before #4152, whose inference is exponential in the ops. */
internal class ListShapeHarness<S : Quilted<S>>(
    val initial: S,
    val alphabet: List<LatticeOp<S>>,
    val serializer: KSerializer<S>,
)

/**
 * The positive control for `verifyAlphabetInference`: the same eight ops in the old shape. Compiled
 * only with `-Pkuilt.alphabetInference.control=true`, and then the task must time out.
 */
internal fun listShapeBinding() = ListShapeHarness(
    initial = PNCounter.ZERO,
    alphabet = listOf(
        LatticeOp("inc-1", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 1L)) },
        LatticeOp("inc-2", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 2L)) },
        LatticeOp("inc-3", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 3L)) },
        LatticeOp("inc-4", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 4L)) },
        LatticeOp("dec-1", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 1L)) },
        LatticeOp("dec-2", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 2L)) },
        LatticeOp("dec-3", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 3L)) },
        LatticeOp("dec-4", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 4L)) },
    ),
    serializer = PNCounter.serializer(),
)
