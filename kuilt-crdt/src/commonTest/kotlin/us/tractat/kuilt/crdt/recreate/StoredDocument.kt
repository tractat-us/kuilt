package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.DocumentNode
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.ReplicaId

/** [JsonCrdt] behind the search's interface, written and read as an app does it. */
internal object StoredDocument : DocumentUnderTest<JsonCrdt> {
    override val empty: JsonCrdt = JsonCrdt.empty()

    override fun act(state: JsonCrdt, replica: ReplicaId, edit: Edit): JsonCrdt {
        val path = edit.path.drop(1).fold(JsonPath((edit.path.first() as Go.Key).name)) { way, step ->
            when (step) {
                is Go.Key -> way / step.name
                is Go.Index -> way / state.elements(way)[step.index]
            }
        }
        return state.edit(replica) {
            when (edit) {
                is Edit.Put -> set(path, contentOf(edit.json))
                is Edit.Insert -> insert(path, elements(path).getOrNull(edit.index - 1), contentOf(edit.json))
                is Edit.Remove -> remove(path)
            }
        }.delta
    }

    override fun join(left: JsonCrdt, right: JsonCrdt): JsonCrdt = left.piece(right)

    override fun view(state: JsonCrdt): Map<String, Json> = state.content.fields.mapValues { jsonOf(it.value) }

    override fun held(state: JsonCrdt): Map<Int, List<String>> =
        state.keys.flatMap { valuesIn(checkNotNull(state.document[it]), listOf(it)) }.associate { (value, at) -> stampOf(value) to at }

    /** Every value held here or below, also one that a reader does not see because something stands over it. */
    private fun valuesIn(node: DocumentNode, here: List<String>): List<Pair<JsonValue, List<String>>> =
        node.values.values.values.map { it to here } +
            node.fields.entries.flatMap { (key, below) -> valuesIn(below, here + key) } +
            node.elements.entries.values.flatMap { valuesIn(it, here + ELEMENT) }

    private fun contentOf(json: Json): JsonContent = when (json) {
        is Json.Value -> JsonContent.Value(json.candidates)
        is Json.Object -> JsonContent.Object(json.fields.mapValues { contentOf(it.value) })
        is Json.List -> JsonContent.List(json.elements.map(::contentOf))
    }

    private fun jsonOf(content: JsonContent): Json = when (content) {
        is JsonContent.Value -> Json.Value(content.candidates)
        is JsonContent.Object -> Json.Object(content.fields.mapValues { jsonOf(it.value) })
        is JsonContent.List -> Json.List(content.elements.map(::jsonOf))
    }
}
