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
 *
 * [nestedId] names the replica that nested values are written under. The document as it ships uses
 * the writer's own id. A test passes one id for each write to see what the smallest fix would do:
 * then no nested dot is ever minted twice, and nothing else changes.
 */
internal class TodaysDocument(
    private val nestedId: (ReplicaId, Int) -> ReplicaId = { replica, _ -> replica },
) : DocumentUnderTest<JsonCrdt> {

    override val empty: JsonCrdt = JsonCrdt.empty(ReplicaId("nobody"))

    override fun act(state: JsonCrdt, others: List<JsonCrdt>, replica: ReplicaId, action: Action, stamp: Int): JsonCrdt? {
        val doc = state.withReplica(replica)
        val nested = nestedId(replica, stamp)
        return when (action) {
            is Action.Write -> doc.set(action.path.first(), written(doc[action.path.first()], action.path.drop(1), nested, stamp)).delta
            is Action.Remove -> removed(doc, action.path)
            is Action.Insert -> doc.set(LIST, JsonNode.Array(inserted(rgaOf(doc), action.atFront, nested, stamp))).delta
            Action.EditFirst, Action.Listen, Action.CleanUp -> null
            Action.RemoveFirst -> rgaOf(doc).removeAt(0)?.let { (rga, _) -> doc.set(LIST, JsonNode.Array(rga)).delta }
        }
    }

    private fun written(node: JsonNode?, path: List<String>, replica: ReplicaId, stamp: Int): JsonNode {
        if (path.isEmpty()) return leaf((node as? JsonNode.Leaf)?.register ?: MVRegister.empty(), replica, stamp)
        val map = (node as? JsonNode.Object)?.map ?: ORMap.empty()
        return JsonNode.Object(map.piece { it.put(replica, path.first(), written(map[path.first()], path.drop(1), replica, stamp)) })
    }

    private fun leaf(register: MVRegister<JsonValue>, replica: ReplicaId, stamp: Int): JsonNode =
        JsonNode.Leaf(register.set(replica, JsonValue.Num(stamp.toDouble())))

    private fun removed(doc: JsonCrdt, path: List<String>): JsonCrdt? {
        if (path.size == 1) return doc.remove(path.single()).delta
        val map = (doc[path.first()] as? JsonNode.Object)?.map ?: return null
        return doc.set(path.first(), JsonNode.Object(map.piece(map.remove(path.drop(1).single())))).delta
    }

    private fun rgaOf(doc: JsonCrdt): Rga<JsonNode> = (doc[LIST] as? JsonNode.Array)?.rga ?: Rga.empty()

    private fun inserted(rga: Rga<JsonNode>, atFront: Boolean, replica: ReplicaId, stamp: Int): Rga<JsonNode> {
        val after = if (atFront) RgaId.HEAD else rga.entries().lastOrNull()?.first ?: RgaId.HEAD
        return rga.insertAfter(replica, after, leaf(MVRegister.empty(), replica, stamp)).first
    }

    override fun join(left: JsonCrdt, right: JsonCrdt): JsonCrdt = left.piece(right)

    override fun places(state: JsonCrdt): Map<Int, List<String>> =
        state.keys.flatMap { placesIn(checkNotNull(state[it]), listOf(it)) }.toMap()

    private fun placesIn(node: JsonNode, at: List<String>): List<Pair<Int, List<String>>> = when (node) {
        is JsonNode.Leaf -> node.register.values.map { (it as JsonValue.Num).value.toInt() to at }
        is JsonNode.Object -> node.map.keys.flatMap { placesIn(checkNotNull(node.map[it]), at + it) }
        is JsonNode.Array -> node.rga.toList().flatMap { placesIn(it, at + "#") }
    }

    override fun listOrder(state: JsonCrdt): List<Int> =
        rgaOf(state).toList().flatMap { element -> placesIn(element, emptyList()).map { it.first } }
}
