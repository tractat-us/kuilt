package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.CausalMap
import us.tractat.kuilt.crdt.Document
import us.tractat.kuilt.crdt.DocumentNode
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.PathStep
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.insert
import us.tractat.kuilt.crdt.remove
import us.tractat.kuilt.crdt.set

/** The [Document] that replaces today's, behind the search's interface. */
internal object StoredDocument : DocumentUnderTest<Document> {
    override val empty: Document = CausalMap.empty()

    override fun act(state: Document, replica: ReplicaId, edit: Edit): Document {
        val path = mutableListOf<PathStep>()
        var node: DocumentNode? = null
        for (step in edit.path) {
            path += when (step) {
                is Go.Key -> PathStep.Key(step.name)
                is Go.Index -> PathStep.Element(checkNotNull(node).order()[step.index])
            }
            node = if (path.size == 1) state[(step as Go.Key).name] else node?.at(path.last())
        }
        return when (edit) {
            is Edit.Put -> state.set(replica, path, contentOf(edit.json))
            is Edit.Insert -> state.insert(replica, path, node?.order()?.getOrNull(edit.index - 1), contentOf(edit.json))
            is Edit.Remove -> state.remove(replica, path)
        }.delta
    }

    override fun join(left: Document, right: Document): Document = left.piece(right)

    override fun view(state: Document): Map<String, Json> = state.keys.associateWith { jsonOf(checkNotNull(state[it]?.read())) }

    override fun held(state: Document): Map<Int, List<String>> =
        state.keys.flatMap { valuesIn(checkNotNull(state[it]), listOf(it)) }.associate { (value, at) -> stampOf(value) to at }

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
