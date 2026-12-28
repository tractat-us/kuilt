package us.tractat.kuilt.crdt.recreate

/** One step of a path in the rule. An element is named by the stamp of the action that put it there. */
internal sealed interface Step {
    data class Key(val name: String) : Step
    data class Item(val stamp: Int) : Step
}

internal enum class Kind { VALUE, OBJECT, LIST }

/** Something an action said: that there is a value, an object or a list at [path]. */
internal data class Fact(val stamp: Int, val path: List<Step>, val kind: Kind)

/** One action in a history, as the rule sees it. */
internal class Said(val stamp: Int, val facts: Set<Fact>, val takesAway: Set<Fact>)

/**
 * **The plain rule** that a document has to keep, worked out with no document at all:
 *
 * > What somebody wrote is there if it reached you, unless a change by somebody whom it had reached also
 * > reached you, and that change replaced or removed it.
 *
 * To write something is to say what stands at its path, and that everything on the way is an object
 * or a list. That takes the place of all that the author had at the path and on the way, and takes away what
 * cannot stand beside it: fields where the write needs a list, and elements where it needs an object. To
 * remove something takes away all that the author had there, and says nothing.
 */
internal object Rule {
    fun left(received: Collection<Said>): Set<Fact> =
        received.flatMapTo(mutableSetOf()) { it.facts } - received.flatMapTo(mutableSetOf()) { it.takesAway }

    fun write(stamp: Int, at: List<Step>, json: Json, had: Set<Fact>): Said {
        val onTheWay = at.indices.map { Fact(stamp, at.subList(0, it), kindAbove(at[it])) }.filter { it.path.isNotEmpty() }
        return Said(stamp, (onTheWay + contents(stamp, at, json)).toSet(), had.filterTo(mutableSetOf()) { inTheWay(it, at) })
    }

    fun remove(stamp: Int, at: List<Step>, had: Set<Fact>): Said =
        Said(stamp, emptySet(), had.filterTo(mutableSetOf()) { it.path.startsWith(at) })

    private fun contents(stamp: Int, at: List<Step>, json: Json): List<Fact> = when (json) {
        is Json.Value -> listOf(Fact(stamp, at, Kind.VALUE))
        is Json.Object -> json.fields.flatMap { (key, it) -> contents(stamp, at + Step.Key(key), it) } + Fact(stamp, at, Kind.OBJECT)
        // Only one element for each action, or two of them would have one name.
        is Json.List -> json.elements.also { check(it.size <= 1) }.flatMap { contents(stamp, at + Step.Item(stamp), it) } + Fact(stamp, at, Kind.LIST)
    }

    private fun inTheWay(fact: Fact, written: List<Step>): Boolean {
        if (fact.path.startsWith(written)) return true
        // On the way: the write says anew what stands there.
        val fork = fact.path.indices.firstOrNull { fact.path[it] != written[it] } ?: return true
        // Beside it: it stays if both are fields, or both are elements, of the same thing.
        return kindAbove(fact.path[fork]) != kindAbove(written[fork])
    }

    private fun kindAbove(step: Step): Kind = if (step is Step.Key) Kind.OBJECT else Kind.LIST
}

private fun <T> List<T>.startsWith(prefix: List<T>): Boolean = size >= prefix.size && subList(0, prefix.size) == prefix

/** The document that a set of facts describes. Only the order of its lists is open. */
internal class Wanted private constructor(facts: Set<Fact>, private val depth: Int) {
    constructor(facts: Set<Fact>) : this(facts, 0)

    private val here = facts.filter { it.path.size == depth }
    private val below = facts.filter { it.path.size > depth }.groupBy { it.path[depth] }.mapValues { Wanted(it.value.toSet(), depth + 1) }
    private val fields = below.filterKeys { it is Step.Key }.mapKeys { (it.key as Step.Key).name }
    private val items = below.filterKeys { it is Step.Item }.mapKeys { (it.key as Step.Item).stamp }
    private val values = here.filter { it.kind == Kind.VALUE }.mapTo(mutableSetOf()) { it.stamp }
    private val kind = when {
        depth == 0 || fields.isNotEmpty() || here.any { it.kind == Kind.OBJECT } -> Kind.OBJECT
        items.isNotEmpty() || here.any { it.kind == Kind.LIST } -> Kind.LIST
        else -> Kind.VALUE
    }

    /** The stamps of the values in sight. */
    private val shown: Set<Int> = when (kind) {
        Kind.OBJECT -> fields.values.flatMapTo(mutableSetOf()) { it.shown }
        Kind.LIST -> items.values.flatMapTo(mutableSetOf()) { it.shown }
        Kind.VALUE -> values
    }

    /**
     * Whether [found] is this document. The order of every list in it goes into [orders], by path.
     * An element is known by the values in it. Two that hold none cannot be told apart, and are `null` there.
     */
    fun matches(found: Json, orders: MutableMap<List<Step>, List<Int?>>, path: List<Step> = emptyList()): Boolean = when (kind) {
        Kind.OBJECT -> found is Json.Object && found.fields.keys == fields.keys &&
            fields.all { (key, it) -> it.matches(found.fields.getValue(key), orders, path + Step.Key(key)) }
        Kind.VALUE -> found is Json.Value && found.candidates.mapTo(mutableSetOf(), ::stampOf) == values
        Kind.LIST -> found is Json.List && found.elements.size == items.size && matchesItems(found, orders, path)
    }

    private fun matchesItems(found: Json.List, orders: MutableMap<List<Step>, List<Int?>>, path: List<Step>): Boolean {
        val byShown = items.entries.groupBy({ it.value.shown }, { it.key })
        val names = found.elements.map { element -> byShown[stampsIn(element)] ?: return false }
        orders[path] = names.map { it.singleOrNull() }
        return names.toSet().sumOf { it.size } == items.size && names.zip(found.elements).all { (stamps, element) ->
            stamps.any { items.getValue(it).matches(element, orders, path + Step.Item(it)) }
        }
    }
}

private fun stampsIn(json: Json): Set<Int> = when (json) {
    is Json.Value -> json.candidates.mapTo(mutableSetOf(), ::stampOf)
    is Json.Object -> json.fields.values.flatMapTo(mutableSetOf(), ::stampsIn)
    is Json.List -> json.elements.flatMapTo(mutableSetOf(), ::stampsIn)
}
