package us.tractat.kuilt.conformance.lattice.tripwire

import us.tractat.kuilt.conformance.lattice.LatticeLawHarness
import us.tractat.kuilt.conformance.lattice.OpKind
import us.tractat.kuilt.conformance.lattice.VacuityFloors
import us.tractat.kuilt.crdt.PNCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * Eight ops, declared the way a binding declares them: untyped lambdas, the state type never written
 * out. `verifyAlphabetInference` compiles this file, and nothing runs it (#4152).
 *
 * When the harness API changes, migrate this file as a binding would be migrated, and keep the eight
 * untyped ops. Spelling out a type here would hide the slow inference the task looks for.
 */
internal fun eightOpBinding() = LatticeLawHarness(
    initial = PNCounter.ZERO,
    alphabet = {
        op("inc-1", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 1L)) }
        op("inc-2", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 2L)) }
        op("inc-3", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 3L)) }
        op("inc-4", OpKind.ASSERT) { state, r, _ -> state.piece(state.increment(ReplicaId("R$r"), 4L)) }
        op("dec-1", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 1L)) }
        op("dec-2", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 2L)) }
        op("dec-3", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 3L)) }
        op("dec-4", OpKind.ASSERT) { state, r, _ -> state.piece(state.decrement(ReplicaId("R$r"), 4L)) }
    },
    floors = VacuityFloors.NOTHING_TO_RETIRE,
    serializer = PNCounter.serializer(),
)
