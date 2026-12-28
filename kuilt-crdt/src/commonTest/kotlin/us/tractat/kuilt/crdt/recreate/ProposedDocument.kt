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
import us.tractat.kuilt.crdt.LatticeDotFun
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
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
    /** One dot for each time an object was made here, so that an empty one can be told from none. */
    val objects: DotSet = DotSet(),
    val fields: DotMap<String, Node> = DotMap(),
    /** The same for a list. */
    val lists: DotSet = DotSet(),
    /** Where each element of the list stands. Kept when an element is removed, since others stand after it. */
    val places: LatticeDotFun<Place> = LatticeDotFun(),
    /** What each element holds, by the dot of its place. */
    val elements: DotMap<Dot, Node> = DotMap(),
) : DotStore<Node> {

    override val dots: Set<Dot>
        get() = buildSet {
            addAll(values.dots)
            addAll(objectDots)
            addAll(listDots)
        }

    val objectDots: Set<Dot> get() = objects.dots + fields.dots
    val listDots: Set<Dot>
        get() = lists.dots + places.dots + places.values.values.flatMap { it.removedBy } + elements.dots

    override val isBottom: Boolean
        get() = values.isBottom && objects.isBottom && fields.isBottom && lists.isBottom && places.isBottom && elements.isBottom

    override val empty: Node get() = Node()

    override fun join(other: Node, context: DotContext, otherContext: DotContext): Node = Node(
        values.join(other.values, context, otherContext),
        objects.join(other.objects, context, otherContext),
        fields.join(other.fields, context, otherContext),
        lists.join(other.lists, context, otherContext),
        places.join(other.places, context, otherContext),
        elements.join(other.elements, context, otherContext),
    )

    /** The elements in sight, in order. One whose place is gone, or not here yet, comes first. */
    fun order(): List<Dot> {
        val held = places.values
        val after = held.entries.groupBy(
            { (dot, place) -> place.after?.takeIf { before -> held[before].let { it != null && it.lamport < place.lamport } && before != dot } },
            { it.key },
        )
        val sorted = mutableListOf<Dot>()
        val waiting = ArrayDeque<Dot>()
        val newestFirst = compareByDescending<Dot> { held.getValue(it).lamport }.thenByDescending { it }
        fun push(anchor: Dot?) = after[anchor].orEmpty().sortedWith(newestFirst).asReversed().forEach(waiting::addLast)
        push(null)
        while (waiting.isNotEmpty()) waiting.removeLast().let { sorted += it; push(it) }
        val unplaced = elements.entries.keys.filter { it !in held }.sorted()
        return (unplaced + sorted).filter { elements.entries[it]?.read() != null }
    }

    /** What a reader sees: an object before a list before a value, and `null` when nothing is here. */
    fun read(): Json? {
        val seen = fields.entries.mapNotNull { (key, node) -> node.read()?.let { key to it } }.toMap()
        if (seen.isNotEmpty() || !objects.isBottom) return Json.Object(seen)
        val order = order()
        if (order.isNotEmpty() || !lists.isBottom) return Json.List(order.map { checkNotNull(elements.entries.getValue(it).read()) })
        return if (values.isBottom) null else Json.Value(values.values.entries.sortedBy { it.key }.map { it.value }.toSet())
    }

    /** Every plain value held here or below, with where it stands. Those of a kind that [read] passes over are included. */
    fun valuesAt(here: List<String>): List<Pair<JsonValue, List<String>>> =
        values.values.values.map { it to here } +
            fields.entries.flatMap { (key, node) -> node.valuesAt(here + key) } +
            elements.entries.values.flatMap { it.valuesAt(here + "#") }

    override fun equals(other: Any?): Boolean = other is Node && values == other.values && objects == other.objects &&
        fields == other.fields && lists == other.lists && places == other.places && elements == other.elements

    override fun hashCode(): Int =
        listOf(values, objects, fields, lists, places, elements).fold(0) { hash, part -> 31 * hash + part.hashCode() }

    override fun toString(): String = "Node($values, $objects, $fields, $lists, $places, $elements)"
}

/**
 * Where an element stands: straight after [after], or at the front. Fixed when it is made.
 *
 * [removedBy] grows by one dot each time somebody removes the element. Merging does not need it.
 * It is there so that a later clean-up can tell, from what each peer says it has received, that
 * everybody knows of the removal and nobody can still put something after this place.
 */
@Serializable
internal data class Place(
    val lamport: Long,
    val after: Dot? = null,
    val removedBy: Set<Dot> = emptySet(),
) : Quilted<Place> {
    override fun piece(other: Place): Place = copy(removedBy = removedBy + other.removedBy)
}

/** What a caller writes, and what a reader gets. No dots, so nobody can write under a stale name. */
internal sealed interface Json {
    data class Value(val candidates: Set<JsonValue>) : Json {
        constructor(value: JsonValue) : this(setOf(value))
    }
    data class Object(val fields: Map<String, Json> = emptyMap()) : Json
    data class List(val elements: kotlin.collections.List<Json> = emptyList()) : Json
}

/** One step on the way to a place. */
internal sealed interface At {
    data class Key(val name: String) : At
    data class Element(val place: Dot) : At
}

internal typealias Document = CausalMap<String, Node>

/** Put [json] at [path], in place of all that is there. Objects on the way are made if missing. */
internal fun Document.write(replica: ReplicaId, path: List<At>, json: Json): Patch<Document> =
    change(replica, path) { slot -> Change(slot.build(json), retired = slot.store.dots) }

/** Take away [path] and all that is under it. */
internal fun Document.remove(replica: ReplicaId, path: List<At>): Patch<Document> =
    if (path.size == 1) remove((path.single() as At.Key).name) else change(replica, path) { slot -> Change(Node(), retired = slot.store.dots) }

/** Add [json] to the list at [path], after the element at [after], or at the front. */
internal fun Document.insert(replica: ReplicaId, path: List<At>, after: Dot?, json: Json): Patch<Document> =
    change(replica, path) { slot ->
        val node = slot.store
        require(after == null || node.elements.entries[after]?.read() != null) { "no element in sight at $after" }
        val added = slot.placed(json, after, (node.places.values.values.maxOfOrNull { it.lamport } ?: 0L) + 1L)
        val made = if (!node.lists.isBottom) DotSet() else DotSet(setOf(slot.mint()))
        Change(
            Node(lists = made, places = added.places, elements = added.elements),
            retired = node.values.dots + node.objectDots,
        )
    }

private fun Document.change(replica: ReplicaId, path: List<At>, edit: (Slot<Node>) -> Change<Node>): Patch<Document> =
    apply(replica, (path.first() as At.Key).name, Node()) { slot -> slot.within(path.drop(1), edit) }

private fun Slot<Node>.within(path: List<At>, edit: (Slot<Node>) -> Change<Node>): Change<Node> =
    when (val step = path.firstOrNull()) {
        null -> edit(this)
        is At.Key -> inField(step.name, path.drop(1), edit)
        is At.Element -> inElement(step.place, path.drop(1), edit)
    }

private fun Slot<Node>.inField(key: String, rest: List<At>, edit: (Slot<Node>) -> Change<Node>): Change<Node> {
    val inner = narrow(store.fields.entries[key] ?: Node()).within(rest, edit)
    if (inner.store.isBottom) return Change(Node(), inner.retired)
    val made = if (!store.objects.isBottom) DotSet() else DotSet(setOf(mint()))
    return Change(
        Node(objects = made, fields = DotMap(mapOf(key to inner.store))),
        retired = inner.retired + store.values.dots + store.listDots,
    )
}

private fun Slot<Node>.inElement(at: Dot, rest: List<At>, edit: (Slot<Node>) -> Change<Node>): Change<Node> {
    val held = requireNotNull(store.elements.entries[at]?.takeIf { it.read() != null }) { "no element in sight at $at" }
    val inner = narrow(held).within(rest, edit)
    val gone = rest.isEmpty() && inner.store.isBottom
    val place = store.places.values[at]
    val marked = if (gone && place != null) mapOf(at to place.copy(removedBy = setOf(mint()))) else emptyMap()
    val elements = if (inner.store.isBottom) DotMap() else DotMap(mapOf(at to inner.store))
    return Change(Node(places = LatticeDotFun(marked), elements = elements), inner.retired)
}

private fun Slot<Node>.build(json: Json): Node = when (json) {
    is Json.Value -> Node(values = DotFun(json.candidates.associateBy { mint() }))
    is Json.Object -> Node(objects = DotSet(setOf(mint())), fields = DotMap(json.fields.mapValues { build(it.value) }))
    is Json.List -> json.elements.fold(Node(lists = DotSet(setOf(mint()))) to (null as Dot?)) { (list, last), element ->
        val next = placed(element, last, list.places.values.size + 1L)
        Node(
            lists = list.lists,
            places = LatticeDotFun(list.places.values + next.places.values),
            elements = DotMap(list.elements.entries + next.elements.entries),
        ) to next.places.values.keys.single()
    }.first
}

private fun Slot<Node>.placed(json: Json, after: Dot?, lamport: Long): Node {
    val at = mint()
    return Node(places = LatticeDotFun(mapOf(at to Place(lamport, after))), elements = DotMap(mapOf(at to build(json))))
}

/** Which half of the clean-up rule to leave out, to see that the search notices. */
internal enum class CleanUpRule { WHOLE, WITHOUT_WAITING_FOR_ALL, WITHOUT_LOOKING_FOR_FOLLOWERS }

/**
 * Forget the places in the list at [key] that nobody needs. Such a place holds no element, and
 * 1. everybody has said that they know of its removal, so nobody will put anything after it;
 * 2. all that anybody has said they have is here, so what was put after it before that is here too;
 * 3. nothing here stands after it.
 *
 * [told] is what each other person has said they received. Only the run without gaps counts: what
 * somebody holds beyond a gap says nothing about what else its author made before.
 */
internal fun Document.cleanUp(
    replica: ReplicaId,
    key: String,
    told: List<DotContext>,
    rule: CleanUpRule = CleanUpRule.WHOLE,
): Patch<Document>? {
    val node = this[key] ?: return null
    val held = node.places.values
    val allKnow = { dot: Dot -> told.all { it.covers(dot) } }
    val nothingMissing = told.all { row -> row.vv.all { (author, seq) -> (context.vv[author] ?: 0L) >= seq } }
    val leaned = held.values.mapNotNullTo(mutableSetOf()) { it.after }
    val done = held.filter { (dot, place) ->
        val known = rule == CleanUpRule.WITHOUT_WAITING_FOR_ALL || nothingMissing && place.removedBy.any(allKnow)
        val free = rule == CleanUpRule.WITHOUT_LOOKING_FOR_FOLLOWERS || dot !in leaned
        place.removedBy.isNotEmpty() && dot !in node.elements.entries && known && free
    }
    if (done.isEmpty()) return null
    return apply(replica, key, Node()) { Change(Node(), retired = done.keys + done.values.flatMap { it.removedBy }) }
}

private fun DotContext.covers(dot: Dot): Boolean = (vv[dot.replica] ?: 0L) >= dot.seq

/** [Document] behind the search's interface. */
internal class ProposedDocument(private val rule: CleanUpRule = CleanUpRule.WHOLE) : DocumentUnderTest<Document> {
    override val empty: Document = CausalMap.empty()

    override fun act(state: Document, others: List<Document>, replica: ReplicaId, action: Action, stamp: Int): Document? {
        val list = listOf(At.Key(LIST))
        val value = Json.Value(JsonValue.Num(stamp.toDouble()))
        val order = state[LIST]?.order().orEmpty()
        return when (action) {
            is Action.Write -> state.write(replica, action.path.map(At::Key), value)
            is Action.Remove -> state.remove(replica, action.path.map(At::Key))
            is Action.Insert -> state.insert(replica, list, if (action.atFront) null else order.lastOrNull(), value)
            Action.EditFirst -> order.firstOrNull()?.let { state.write(replica, list + At.Element(it), value) }
            Action.RemoveFirst -> order.firstOrNull()?.let { state.remove(replica, list + At.Element(it)) }
            Action.Listen -> Patch(empty)
            Action.CleanUp -> state.cleanUp(replica, LIST, others.map { it.context }, rule)
        }?.delta
    }

    override fun join(left: Document, right: Document): Document = left.piece(right)

    override fun places(state: Document): Map<Int, List<String>> =
        state.keys.flatMap { key -> state[key]?.valuesAt(listOf(key)).orEmpty() }.associate { (value, at) -> stampOf(value) to at }

    override fun listOrder(state: Document): List<Int> = state[LIST]?.let { node ->
        node.order().flatMap { node.elements.entries.getValue(it).valuesAt(emptyList()).map { stampOf(it.first) }.take(1) }
    }.orEmpty()

    private fun stampOf(value: JsonValue): Int = (value as JsonValue.Num).value.toInt()
}
