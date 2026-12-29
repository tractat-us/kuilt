package us.tractat.kuilt.conformance.lattice

import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import kotlin.random.Random

/**
 * Convergence stress-test for [JsonCrdt].
 *
 * Values, objects and lists are written to a few keys and below them, and keys and single elements are removed. So people often
 * write different kinds at one key at once, and remove what somebody else is writing.
 */
internal class JsonCrdtConvergenceTest : LatticeLawSuite<JsonCrdt>() {

    private val replicaIds = List(3) { ReplicaId("R$it") }
    private val keys = listOf("k0", "k1", "k2").map(::JsonPath)

    /** Below the top level: a field in an object, and a list in it. A write there makes what is missing on the way. */
    private val fields = keys + (keys[0] / "a" / "b")
    private val lists = keys + (keys[0] / "list")

    private fun <T> List<T>.any(random: Random): T = this[random.nextInt(size)]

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
                state.piece { it.edit(replicaIds[replica]) { set(fields.any(random), JsonContent.Value("v${random.nextInt(4)}")) } }
            }
            op("insert-roam", OpKind.ASSERT) { state, replica, random ->
                val list = lists.any(random)
                val content = if (random.nextInt(3) == 0) JsonContent.List(JsonContent.Value("inner")) else JsonContent.Value("item")
                state.piece { it.edit(replicaIds[replica]) { insert(list, elements(list).lastOrNull(), content) } }
            }
            op("remove", OpKind.RETIRE) { state, replica, _ ->
                state.piece { it.edit(replicaIds[replica]) { remove(focusKey) } }
            }
            op("remove-roam", OpKind.RETIRE) { state, replica, random ->
                // One element out of a list, or else a whole key.
                val elements = lists.flatMap { list -> state.elements(list).map { list / it } }
                val place = if (elements.isNotEmpty() && random.nextBoolean()) elements.any(random) else keys.any(random)
                state.piece { it.edit(replicaIds[replica]) { remove(place) } }
            }
        },
        // No-op ceiling tightened from the shared 25% default. Measured over seeds `0..15` — the
        // window `generatorIsNotVacuous` runs — this binding reads **9.2%**. The ceiling sits at the
        // midpoint of that and the lower of the two rates it must catch. See
        // `VacuityFloors.maxNoOpSteps` for the rule and for why the shared default cannot do this job.
        //  - the leading assert removed from the pool builder: 16.6%.
        //  - #2158's shape, retirement dead off replica 0: 14.6%.
        floors = VacuityFloors(maxNoOpSteps = 0.12),
        serializer = JsonCrdt.serializer(),
        replicaCount = 3,
        opsPerReplica = 8,
    )
}
