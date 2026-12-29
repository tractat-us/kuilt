package us.tractat.kuilt.conformance.lattice

import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * Convergence stress-test for [JsonCrdt].
 *
 * Values, objects and lists are written to a few keys, and the keys are removed. So people often write different kinds at one key at
 * once, and remove what somebody else is writing.
 */
internal class JsonCrdtConvergenceTest : LatticeLawSuite<JsonCrdt>() {

    private val replicaIds = List(3) { ReplicaId("R$it") }
    private val keys = listOf("k0", "k1", "k2").map(::JsonPath)

    /** The key the critical shape's three steps agree on — see the alphabet's comment. */
    private val focusKey get() = keys[0]

    override fun newHarness(): LatticeLawHarness<JsonCrdt> = LatticeLawHarness(
        initial = JsonCrdt.empty(),
        // The derived shape is `set-leaf · remove · set-obj` on the focus key: assert a scalar,
        // retire it, then re-assert a node of a *different* type. Coming back as an object rather
        // than another leaf is what makes the re-assertion visible — a lattice that let the retired
        // leaf survive would have to reconcile it against the object, and the cross-type tiebreak
        // is where that shows.
        alphabet = {
            op("set-leaf", OpKind.ASSERT) { state, replica, random ->
                state.piece { it.edit(replicaIds[replica]) { set(focusKey, JsonContent.Value("v${random.nextInt(4)}")) } }
            }
            op("set-obj", OpKind.ASSERT) { state, replica, _ ->
                state.piece { it.edit(replicaIds[replica]) { set(focusKey, JsonContent.Object("f" to JsonContent.Value("obj"))) } }
            }
            op("set-leaf-roam", OpKind.ASSERT) { state, replica, random ->
                state.piece { it.edit(replicaIds[replica]) { set(keys[random.nextInt(keys.size)], JsonContent.Value("v${random.nextInt(4)}")) } }
            }
            op("insert-roam", OpKind.ASSERT) { state, replica, random ->
                val key = keys[random.nextInt(keys.size)]
                state.piece { it.edit(replicaIds[replica]) { insert(key, elements(key).lastOrNull(), JsonContent.Value("item")) } }
            }
            op("remove", OpKind.RETIRE) { state, replica, _ ->
                state.piece { it.edit(replicaIds[replica]) { remove(focusKey) } }
            }
            op("remove-roam", OpKind.RETIRE) { state, replica, random ->
                state.piece { it.edit(replicaIds[replica]) { remove(keys[random.nextInt(keys.size)]) } }
            }
        },
        // No-op ceiling tightened from the shared 25% default. Measured over seeds `0..15` — the
        // window `generatorIsNotVacuous` runs — this binding reads **11.5%**; the ceiling sits at
        // 15%, a 3.5-point margin. See `VacuityFloors.maxNoOpSteps` for the rule and for why the
        // shared default cannot do this job. What the 15% catches that 25% did not:
        //  - the leading assert removed from the pool builder: 18.6%, reds by 3.6 points.
        //  - NOT #2158's shape: retirement dead off replica 0 reads 13.7%, under this ceiling. The
        //    healthy and crippled rates are 2.2 points apart here, too narrow for a ceiling to
        //    separate them without reading as noise on the next generator edit.
        floors = VacuityFloors(maxNoOpSteps = 0.15),
        serializer = JsonCrdt.serializer(),
        replicaCount = 3,
        opsPerReplica = 8,
    )
}
