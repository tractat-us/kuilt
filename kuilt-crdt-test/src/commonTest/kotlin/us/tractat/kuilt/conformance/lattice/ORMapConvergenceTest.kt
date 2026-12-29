package us.tractat.kuilt.conformance.lattice

import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * The key the retire-and-re-assert shape is built on.
 *
 * A critical shape's ops have to agree on what they touch, so the three that form it pin this key
 * rather than drawing one from `random`. The `-roam` variants keep the small random key pool that
 * forces concurrent put/remove collisions across replicas — which is what exercises add-wins.
 */
private const val FOCUS_KEY = "k-0"

private const val HIGH_COUNT = 4
private const val LOW_COUNT = 1

/** The first [count] voters of [replica]. More of them hold fewer, as a higher count holds a lower one. */
private fun voters(replica: ReplicaId, count: Int): GSet<String> =
    GSet.of(*Array(count) { "${replica.value}-$it" })

internal class ORMapConvergenceTest : LatticeLawSuite<ORMap<String, GSet<String>>>() {
    override fun newHarness(): LatticeLawHarness<ORMap<String, GSet<String>>> = LatticeLawHarness(
        initial = ORMap.empty(),
        // Declaration order is load-bearing: `defaultCriticalShapes` takes the first two ASSERT ops
        // and the first RETIRE, so this alphabet's default shape is `put-high · remove · put-low`
        // — the counterexample #2086 needs, in the only order that can see it.
        //
        // `put-low` must be the SECOND assert, not the first. One replica's four voters hold its
        // one, so re-asserting 4 after retiring 1 lands on four whether the retired contribution
        // survived the join or not: measured 0 violations against a lattice provably broken in
        // exactly this way. Re-asserting 1 after retiring 4 separates the two — one voter if the
        // retirement was honoured, four if it was not — and finds it on every seed.
        alphabet = {
            op("put-high", OpKind.ASSERT) { state, replicaIndex, _ ->
                val r = ReplicaId("R$replicaIndex")
                state.piece { it.put(r, FOCUS_KEY, voters(r, HIGH_COUNT)) }
            }
            op("put-low", OpKind.ASSERT) { state, replicaIndex, _ ->
                val r = ReplicaId("R$replicaIndex")
                state.piece { it.put(r, FOCUS_KEY, voters(r, LOW_COUNT)) }
            }
            op("put-roam", OpKind.ASSERT) { state, replicaIndex, random ->
                val r = ReplicaId("R$replicaIndex")
                state.piece { it.put(r, "k-${random.nextInt(0, 3)}", voters(r, random.nextInt(1, 4))) }
            }
            op("remove", OpKind.RETIRE) { state, _, _ ->
                state.piece { it.remove(FOCUS_KEY) }
            }
            // Roams over the keys the state **actually holds**, not over the key pool. Drawing
            // from the pool spent 102 of 126 draws (81%) removing a key that was not there, which
            // absorbs the lattice identity and changes nothing — on its own it was 20% of every
            // step this binding took, and it is what put the whole binding at 27.2% no-ops against
            // Task 5's 25% ceiling. Roaming is the part worth keeping: a remove that lands on a
            // key another replica is concurrently putting is what exercises add-wins, and pinning
            // this op to `FOCUS_KEY` (the cheap way to the same number) would delete that.
            //
            // `sorted()` rather than the set's own order: `keys` is backed by a `HashMap` on JVM
            // and Android and by an insertion-ordered map on Kotlin/Native and wasmJs, so indexing
            // it raw would give the targets different trajectories from the same seed.
            //
            // The empty-state fallback keeps the absent-key case in the alphabet rather than
            // erasing it: "removing an absent key is the identity" is real behaviour worth
            // reaching, and it is still reached whenever a replica has removed everything it
            // holds. It is no longer reached from `initial` — since #2145 every replica takes one
            // leading assert, so no replica starts empty and the bottom-state no-ops this line used
            // to produce (70 of the binding's 115 over seeds 0..63, all of them RETIRE) are gone.
            // `runExhaustiveSmall` still walks a retire against the empty map exhaustively; the
            // pool-built passes (`runOtherJoinLaws`, `runCodecLaws`) no longer reach it. For an
            // `ORMap` that state is the identity, so nothing observable is lost — the two bindings
            // where it is not are `TwoPhaseSet` and `LWWRegister`, and
            // `VacuityFloorSelfTest.aBottomStateRetireIsEffectiveOnTheBindingsThatWriteATombstone`
            // is where that is stated and pinned.
            op("remove-roam", OpKind.RETIRE) { state, _, random ->
                val held = state.keys.sorted()
                val key = if (held.isEmpty()) "k-${random.nextInt(0, 3)}" else held[random.nextInt(held.size)]
                state.piece { it.remove(key) }
            }
        },
        // No-op ceiling tightened from the shared 25% default. Measured over seeds `0..15` — the
        // window `generatorIsNotVacuous` runs — this binding reads **4.2%**; the ceiling sits at
        // 10%, a 5.8-point margin. See `VacuityFloors.maxNoOpSteps` for the rule and for why the
        // shared default cannot do this job. What the 10% catches that 25% did not:
        //  - the leading assert removed from the pool builder: 15.8%, reds by 5.8 points.
        //  - retirement dead off replica 0 (#2158's shape): 17.6%, reds by 7.6 points.
        floors = VacuityFloors(maxNoOpSteps = 0.10),
        serializer = ORMap.serializer(String.serializer(), GSet.serializer(String.serializer())),
        replicaCount = 3,
        opsPerReplica = 8,
    )
}
