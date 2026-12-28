package us.tractat.kuilt.crdt.recreate

import kotlinx.serialization.Serializable
import us.tractat.kuilt.crdt.CausalMap
import us.tractat.kuilt.crdt.CausalMap.Change
import us.tractat.kuilt.crdt.CausalMap.Slot
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.DotContext
import us.tractat.kuilt.crdt.DotFun
import us.tractat.kuilt.crdt.DotMap
import us.tractat.kuilt.crdt.DotSet
import us.tractat.kuilt.crdt.DotStore
import us.tractat.kuilt.crdt.JsonValue
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId

/**
 * **A prototype, to prove the design of #3126 in `docs/architecture/json-document.md`.** One
 * place in a document: everything written there and not yet taken away.
 *
 * It holds no history of its own. Every dot in it comes from the one [DotContext] of the
 * [CausalMap] around it, which is never reset.
 *
 * Two people can write a value and an object to one place at once, so a place can hold several
 * kinds. All of them stay in the state. [read] picks one.
 */
@Serializable
internal class Node(
    /** Plain values: more than one after concurrent writes. */
    val values: DotFun<JsonValue> = DotFun(),
    /** A dot for the last write of an object here, or of anything in it. So an empty one can be told from none. */
    val objects: DotSet = DotSet(),
    val fields: DotMap<String, Node> = DotMap(),
    /** The same as [objects], for a list. */
    val lists: DotSet = DotSet(),
    /** A list is a map whose keys have an order. */
    val elements: DotMap<Position, Node> = DotMap(),
) : DotStore<Node> {

    override val dots: Set<Dot> get() = values.dots + objectDots + listDots
    val objectDots: Set<Dot> get() = objects.dots + fields.dots
    val listDots: Set<Dot> get() = lists.dots + elements.dots

    override val isBottom: Boolean
        get() = values.isBottom && objects.isBottom && lists.isBottom &&
            fields.entries.values.all { it.isBottom } && elements.entries.values.all { it.isBottom }

    override val empty: Node get() = Node()

    override fun join(other: Node, context: DotContext, otherContext: DotContext): Node = Node(
        values.join(other.values, context, otherContext),
        objects.join(other.objects, context, otherContext),
        fields.join(other.fields, context, otherContext),
        lists.join(other.lists, context, otherContext),
        elements.join(other.elements, context, otherContext),
    )

    /** The elements in order. No [DotMap] keeps an empty [Node], so all of them are in sight. */
    fun order(): List<Position> = elements.entries.keys.sorted()

    /** What a reader sees: an object before a list before a value, and `null` when nothing is here. */
    fun read(): Json? = when {
        !objects.isBottom || fields.entries.isNotEmpty() -> Json.Object(fields.entries.mapValues { checkNotNull(it.value.read()) })
        !lists.isBottom || elements.entries.isNotEmpty() -> Json.List(order().map { checkNotNull(elements.entries.getValue(it).read()) })
        values.isBottom -> null
        else -> Json.Value(values.values.values.toSet())
    }

    /** Every plain value held here or below, with where it stands. Those of a kind that [read] passes over are included. */
    fun valuesAt(here: List<String>): List<Pair<JsonValue, List<String>>> =
        values.values.values.map { it to here } +
            fields.entries.flatMap { (key, node) -> node.valuesAt(here + key) } +
            elements.entries.values.flatMap { it.valuesAt(here + ELEMENT) }

    override fun equals(other: Any?): Boolean = other is Node && values == other.values && objects == other.objects &&
        fields == other.fields && lists == other.lists && elements == other.elements

    override fun hashCode(): Int =
        listOf(values, objects, fields, lists, elements).fold(0) { hash, part -> 31 * hash + part.hashCode() }

    override fun toString(): String = "Node($values, $objects, $fields, $lists, $elements)"
}

/** One step on the way to a place. */
internal sealed interface At {
    data class Key(val name: String) : At
    data class Element(val position: Position) : At
}

internal typealias Document = CausalMap<String, Node>

/** Put [json] at [path], in place of all that is there. Objects on the way are made if missing. */
internal fun Document.write(replica: ReplicaId, path: List<At>, json: Json): Patch<Document> =
    change(replica, path) { slot -> Change(slot.build(json), retired = slot.store.dots) }

/** Take away [path] and all that is under it. */
internal fun Document.remove(replica: ReplicaId, path: List<At>): Patch<Document> =
    change(replica, path) { slot -> Change(Node(), retired = slot.store.dots) }

/** Add [json] to the list at [path], after the element at [after], or at the front. */
internal fun Document.insert(replica: ReplicaId, path: List<At>, after: Position?, json: Json): Patch<Document> =
    change(replica, path) { slot ->
        val order = slot.store.order()
        require(after == null || after in order) { "no element at $after" }
        val next = order.getOrNull(if (after == null) 0 else order.indexOf(after) + 1)
        val (position, element) = slot.element(json, after, next)
        slot.throughList(Change(Node(elements = DotMap(mapOf(position to element)))))
    }

private fun Document.change(replica: ReplicaId, path: List<At>, edit: (Slot<Node>) -> Change<Node>): Patch<Document> =
    apply(replica, (path.first() as At.Key).name, Node()) { slot -> slot.within(path.drop(1), edit) }

private fun Slot<Node>.within(path: List<At>, edit: (Slot<Node>) -> Change<Node>): Change<Node> {
    val step = path.firstOrNull() ?: return edit(this)
    val held = when (step) {
        is At.Key -> store.fields.entries[step.name] ?: Node()
        is At.Element -> requireNotNull(store.elements.entries[step.position]) { "no element at $step" }
    }
    val inner = narrow(held).within(path.drop(1), edit)
    // A remove writes nothing, so it says nothing about the places on the way to it.
    if (inner.store.isBottom) return Change(Node(), inner.retired)
    return when (step) {
        is At.Key -> throughObject(Change(Node(fields = DotMap(mapOf(step.name to inner.store))), inner.retired))
        is At.Element -> throughList(Change(Node(elements = DotMap(mapOf(step.position to inner.store))), inner.retired))
    }
}

/** [change] is a write to a field here: this place is an object from now on, and nothing else. */
private fun Slot<Node>.throughObject(change: Change<Node>): Change<Node> = Change(
    Node(objects = DotSet(setOf(mint())), fields = change.store.fields),
    retired = change.retired + store.objects.dots + store.values.dots + store.listDots,
)

/** The same for an element of a list. */
private fun Slot<Node>.throughList(change: Change<Node>): Change<Node> = Change(
    Node(lists = DotSet(setOf(mint())), elements = change.store.elements),
    retired = change.retired + store.lists.dots + store.values.dots + store.objectDots,
)

private fun Slot<Node>.build(json: Json): Node = when (json) {
    is Json.Value -> Node(values = DotFun(json.candidates.associateBy { mint() })).also { require(!it.isBottom) { "a value needs a candidate" } }
    is Json.Object -> Node(objects = DotSet(setOf(mint())), fields = DotMap(json.fields.mapValues { build(it.value) }))
    is Json.List -> {
        val elements = LinkedHashMap<Position, Node>()
        for (element in json.elements) element(element, elements.keys.lastOrNull(), null).let { (at, node) -> elements[at] = node }
        Node(lists = DotSet(setOf(mint())), elements = DotMap(elements))
    }
}

/** A new element. Its position is named by the first dot of what it holds, which no other element has. */
private fun Slot<Node>.element(json: Json, before: Position?, after: Position?): Pair<Position, Node> {
    val node = build(json)
    return Position.between(before, after, node.dots.min()) to node
}

/** [Document] behind the search's interface. */
internal object ProposedDocument : DocumentUnderTest<Document> {
    override val empty: Document = CausalMap.empty()

    override fun act(state: Document, replica: ReplicaId, edit: Edit): Document {
        val path = mutableListOf<At>()
        var node: Node? = null
        for (step in edit.path) {
            val at = when (step) {
                is Go.Key -> At.Key(step.name)
                is Go.Index -> At.Element(checkNotNull(node).order()[step.index])
            }
            node = when (at) {
                is At.Key -> if (path.isEmpty()) state[at.name] else node?.fields?.entries?.get(at.name)
                is At.Element -> node?.elements?.entries?.get(at.position)
            }
            path += at
        }
        return when (edit) {
            is Edit.Put -> state.write(replica, path, edit.json)
            is Edit.Insert -> state.insert(replica, path, node?.order()?.getOrNull(edit.index - 1), edit.json)
            is Edit.Remove -> state.remove(replica, path)
        }.delta
    }

    override fun join(left: Document, right: Document): Document = left.piece(right)

    override fun view(state: Document): Map<String, Json> = state.keys.associateWith { checkNotNull(state[it]?.read()) }

    override fun held(state: Document): Map<Int, List<String>> =
        state.keys.flatMap { key -> state[key]?.valuesAt(listOf(key)).orEmpty() }.associate { (value, at) -> stampOf(value) to at }
}
