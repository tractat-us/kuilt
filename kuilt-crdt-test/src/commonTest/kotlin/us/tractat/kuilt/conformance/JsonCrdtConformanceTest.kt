package us.tractat.kuilt.conformance

import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece

/**
 * Lattice-law conformance for [JsonCrdt].
 *
 * Each sample has a [ReplicaId] of its own. Two samples by one replica that do not build on each other would
 * use one name for two changes, and merging them would lose one.
 *
 * A value, an object and a list stand at one key "k", each by somebody who knew of none, so merging them keeps all three.
 */
internal class JsonCrdtConformanceTest : QuiltedConformanceSuite<JsonCrdt>() {

    private fun by(replica: String, key: String, content: JsonContent): JsonCrdt =
        JsonCrdt.empty().piece { it.edit(ReplicaId(replica)) { set(JsonPath(key), content) } }

    // One replica writes a key, removes it, and writes it again, each time knowing of the last.
    private val r6 = ReplicaId("R6")
    private val j = JsonPath("j")
    private val jAsserted = by("R6", "j", JsonContent.Value("one"))
    private val jRetired = jAsserted.piece { it.edit(r6) { remove(j) } }
    private val jReAsserted = jRetired.piece { it.edit(r6) { set(j, JsonContent.Value("two")) } }

    override fun samples(): List<JsonCrdt> = listOf(
        JsonCrdt.empty(),
        by("R2", "k", JsonContent.Value("scalar")),
        by("R3", "k", JsonContent.Object("x" to JsonContent.Value(1))),
        by("R4", "k", JsonContent.List(JsonContent.Value("item"))),
        by("R5", "name", JsonContent.Value("Alice"))
            .piece { it.edit(ReplicaId("R5")) { set(JsonPath("meta") / "active", JsonContent.Value(true)) } },
        jAsserted,
        jRetired,
        jReAsserted,
    )

    override val retirementIsMeaningful: Boolean get() = true

    override fun retirementReAssertion(): RetirementReAssertion<JsonCrdt> =
        RetirementReAssertion(
            subject = """key "j"""",
            asserted = jAsserted,
            retired = jRetired,
            reAsserted = jReAsserted,
            shows = { "j" in it.keys },
        )
}
