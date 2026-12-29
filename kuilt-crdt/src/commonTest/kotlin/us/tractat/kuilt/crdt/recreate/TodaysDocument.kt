package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonNode
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.MVRegister
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.piece

/**
 * [JsonCrdt] as it is, written the way its KDoc says to: read the node, change it, set it again.
 * It takes plain values only, in fields and as elements of a list at the top, and it cannot change an element.
 *
 * [nestedId] names the replica that nested values are written under. The document as it ships uses
 * the writer's own id. A test passes a new id each time to see what the smallest fix would do:
 * then no nested dot is ever minted twice, and nothing else changes.
 */
internal class TodaysDocument(
    private val nestedId: (ReplicaId, Int) -> ReplicaId = { replica, _ -> replica },
) : DocumentUnderTest<JsonCrdt> {

    override val empty: JsonCrdt = JsonCrdt.empty(ReplicaId("nobody"))

    override fun act(state: JsonCrdt, replica: ReplicaId, edit: Edit): JsonCrdt? {
        val doc = state.withReplica(replica)
        val key = (edit.path.first() as Go.Key).name
        val rest = edit.path.drop(1)
        return when (edit) {
            is Edit.Put -> {
                val names = rest.map { (it as? Go.Key)?.name ?: return null }
                doc.set(key, written(doc[key], names, replica, edit.json as Json.Value))
            }
            is Edit.Insert -> if (rest.isNotEmpty()) return null else doc.set(key, inserted(rgaAt(doc, key), edit, replica))
            is Edit.Remove -> when (val step = rest.singleOrNull()) {
                null -> if (rest.isEmpty()) doc.remove(key) else return null
                is Go.Key -> (doc[key] as? JsonNode.Object)?.map?.let { doc.set(key, JsonNode.Object(it.piece(it.remove(step.name)))) }
                is Go.Index -> rgaAt(doc, key).removeAt(step.index)?.let { doc.set(key, JsonNode.Array(it.first)) }
            }
        }?.delta
    }

    private fun written(node: JsonNode?, path: List<String>, replica: ReplicaId, json: Json.Value): JsonNode {
        if (path.isEmpty()) return leaf((node as? JsonNode.Leaf)?.register ?: MVRegister.empty(), replica, json)
        val map = (node as? JsonNode.Object)?.map ?: ORMap.empty()
        val inner = written(map[path.first()], path.drop(1), replica, json)
        return JsonNode.Object(map.piece { it.put(nested(replica, json), path.first(), inner) })
    }

    private fun inserted(rga: Rga<JsonNode>, edit: Edit.Insert, replica: ReplicaId): JsonNode {
        val json = edit.json as Json.Value
        val after = rga.entries().getOrNull(edit.index - 1)?.first ?: RgaId.HEAD
        return JsonNode.Array(rga.insertAfter(nested(replica, json), after, leaf(MVRegister.empty(), replica, json)).first)
    }

    private fun leaf(register: MVRegister<JsonValue>, replica: ReplicaId, json: Json.Value): JsonNode =
        JsonNode.Leaf(register.set(nested(replica, json), json.candidates.single()))

    private fun nested(replica: ReplicaId, json: Json.Value): ReplicaId = nestedId(replica, stampOf(json.candidates.single()))

    private fun rgaAt(doc: JsonCrdt, key: String): Rga<JsonNode> = (doc[key] as? JsonNode.Array)?.rga ?: Rga.empty()

    override fun join(left: JsonCrdt, right: JsonCrdt): JsonCrdt = left.piece(right)

    override fun view(state: JsonCrdt): Map<String, Json> = state.keys.associateWith { read(checkNotNull(state[it])) }

    private fun read(node: JsonNode): Json = when (node) {
        is JsonNode.Leaf -> Json.Value(node.register.values)
        is JsonNode.Object -> Json.Object(node.map.keys.associateWith { read(checkNotNull(node.map[it])) })
        is JsonNode.Array -> Json.List(node.rga.toList().map(::read))
    }

    override fun held(state: JsonCrdt): Map<Int, List<String>> =
        state.keys.flatMap { placesIn(checkNotNull(state[it]), listOf(it)) }.toMap()

    private fun placesIn(node: JsonNode, at: List<String>): List<Pair<Int, List<String>>> = when (node) {
        is JsonNode.Leaf -> node.register.values.map { stampOf(it) to at }
        is JsonNode.Object -> node.map.keys.flatMap { placesIn(checkNotNull(node.map[it]), at + it) }
        is JsonNode.Array -> node.rga.toList().flatMap { placesIn(it, at + ELEMENT) }
    }
}
