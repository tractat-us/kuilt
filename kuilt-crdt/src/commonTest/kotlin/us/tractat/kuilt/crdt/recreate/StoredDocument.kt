package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.CausalMap
import us.tractat.kuilt.crdt.Document
import us.tractat.kuilt.crdt.DocumentNode
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.PathStep
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.remove
import us.tractat.kuilt.crdt.set

/**
 * The real [Document] behind the search's interface. It has no lists yet, so it answers `null` to
 * every edit that needs one, and [ProposedDocument] stays until it has.
 */
internal object StoredDocument : DocumentUnderTest<Document> {
    override val empty: Document = CausalMap.empty()

    override fun act(state: Document, replica: ReplicaId, edit: Edit): Document? {
        val path = edit.path.map { PathStep.Key((it as? Go.Key ?: return null).name) }
        val delta = when (edit) {
            is Edit.Put -> state.set(replica, path, contentOf(edit.json) ?: return null)
            is Edit.Remove -> state.remove(replica, path)
            is Edit.Insert -> return null
        }.delta
        val places = delta.keys.flatMap { dotsByPlace(checkNotNull(delta[it])) }
        check(places.size == places.toSet().size) { "a dot stands in two places of $delta" }
        return delta
    }

    override fun join(left: Document, right: Document): Document = left.piece(right)

    override fun view(state: Document): Map<String, Json> = state.keys.associateWith { jsonOf(checkNotNull(state[it]?.read())) }

    override fun held(state: Document): Map<Int, List<String>> =
        state.keys.flatMap { valuesIn(checkNotNull(state[it]), listOf(it)) }.associate { (value, at) -> stampOf(value) to at }

    /** Every value held here or below, also one that a reader does not see because an object stands over it. */
    private fun valuesIn(node: DocumentNode, here: List<String>): List<Pair<JsonValue, List<String>>> =
        node.values.values.values.map { it to here } + node.fields.entries.flatMap { (key, below) -> valuesIn(below, here + key) }

    private fun dotsByPlace(node: DocumentNode): List<Dot> =
        node.values.dots + node.objects.dots + node.fields.entries.values.flatMap(::dotsByPlace)

    private fun contentOf(json: Json): JsonContent? = when (json) {
        is Json.Value -> JsonContent.Value(json.candidates)
        is Json.Object -> JsonContent.Object(json.fields.mapValues { contentOf(it.value) ?: return null })
        is Json.List -> null
    }

    private fun jsonOf(content: JsonContent): Json = when (content) {
        is JsonContent.Value -> Json.Value(content.candidates)
        is JsonContent.Object -> Json.Object(content.fields.mapValues { jsonOf(it.value) })
    }
}
