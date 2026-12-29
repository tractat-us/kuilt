package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random

/** One step of a path as a person points at it: by name, or by where it stands in the list they see. */
internal sealed interface Way {
    data class Key(val name: String) : Way

    /** The element at [index], counted round from the start if the list is shorter. */
    data class Nth(val index: Int) : Way
}

internal fun at(vararg names: String): List<Way> = names.map { if (it == ELEMENT) Way.Nth(0) else Way.Key(it) }

/** What an action writes. Each has the stamp of its action in it, but for the empty object. */
internal enum class Shape(val json: (Int) -> Json) {
    VALUE(::stamped),
    OBJECT({ Json.Object(mapOf("x" to stamped(it))) }),
    LIST({ Json.List(listOf(stamped(it))) }),
    EMPTY({ Json.Object() }),
}

/** What somebody can do to a shared document. */
internal sealed interface Action {
    /** Put something at [path], over whatever is there. */
    data class Write(val path: List<Way>, val shape: Shape = Shape.VALUE) : Action

    /** Add an element to the list at [path], before the one at [before], or last if there are not so many. */
    data class Insert(val path: List<Way>, val before: Int, val shape: Shape = Shape.VALUE) : Action

    /** Take away [path] and all that is under it. */
    data class Remove(val path: List<Way>) : Action
}

internal const val LAST: Int = Int.MAX_VALUE

/** One step of a path into a document that a person sees. */
internal sealed interface Go {
    data class Key(val name: String) : Go
    data class Index(val index: Int) : Go
}

/** An [Action] with everything looked up in what its author sees. */
internal sealed interface Edit {
    val path: List<Go>

    data class Put(override val path: List<Go>, val json: Json) : Edit
    data class Insert(override val path: List<Go>, val index: Int, val json: Json) : Edit
    data class Remove(override val path: List<Go>) : Edit
}

/** One document type under test. [D] is both a document and a change to one, as in every delta CRDT. */
internal interface DocumentUnderTest<D : Any> {
    val empty: D

    /** What [edit] by [replica] changes in [state], or `null` if this type has no such edit. */
    fun act(state: D, replica: ReplicaId, edit: Edit): D?

    fun join(left: D, right: D): D

    /** What a reader sees under each key. */
    fun view(state: D): Map<String, Json>

    /** Where each value stands that the document holds, by stamp, those that no reader sees included. An element is [ELEMENT]. */
    fun held(state: D): Map<Int, List<String>>
}

/** What a search found. All but the first three count readers. */
internal class Findings {
    var histories: Int = 0
    var readers: Int = 0

    /** Writes by somebody who had removed something before. */
    var recreations: Int = 0

    /** A value is missing that nobody who had seen it took away. */
    var lost: Int = 0

    /** A value is there that somebody who had seen it took away. */
    var ghosts: Int = 0

    /** The values held are right, and what the reader sees is not. */
    var misread: Int = 0

    /** The same changes in another order gave another document. */
    var diverged: Int = 0

    /** Two elements stand the other way round than their author put them, or than another reader sees them. */
    var reordered: Int = 0

    val faults: List<Int> get() = listOf(lost, ghosts, misread, diverged, reordered)

    private val firstOf: MutableMap<String, String> = mutableMapOf()

    fun note(kind: String, detail: () -> String): Int {
        if (kind !in firstOf) firstOf[kind] = detail()
        return 1
    }

    override fun toString(): String =
        "histories=$histories readers=$readers recreations=$recreations lost=$lost ghosts=$ghosts misread=$misread " +
            "diverged=$diverged reordered=$reordered $firstOf"
}

/** An action that was done. [seen] is a bit set of the earlier ones that had reached its author. */
internal class Done<D : Any>(val person: Int, val action: Action, val seen: Int, val said: Said, val delta: D) {
    val bit: Int get() = 1 shl said.stamp
    override fun toString(): String = "${"ABCD"[person]}#${said.stamp} $action after ${bitsOf(seen)}"
}

internal fun bitsOf(mask: Int): List<Int> = (0 until Int.SIZE_BITS).filter { mask and (1 shl it) != 0 }

/** The order of every list that somebody sees, by path. `null` stands for an element that looks like another one. */
internal typealias Orders = Map<List<Step>, List<Int?>>

/** Which element stands before which, as authors meant it and as readers saw it. It may never change in one history. */
internal class Order(private val pairs: MutableSet<Pair<Int, Int>> = mutableSetOf()) {
    fun copy(): Order = Order(pairs.toMutableSet())

    /** Adds [list], and says whether it agrees with all that was added before. */
    fun agrees(list: List<Int?>): Boolean {
        val known = list.filterNotNull()
        var agrees = true
        for (first in known.indices) for (second in first + 1 until known.size) {
            if (known[second] to known[first] in pairs) agrees = false else pairs += known[first] to known[second]
        }
        return agrees
    }
}

/** Does one action, and looks at what one reader has. Shared by the two searches. */
internal class Judge<D : Any>(private val document: DocumentUnderTest<D>, private val findings: Findings) {
    private val ids = listOf(ReplicaId("A"), ReplicaId("B"), ReplicaId("C"), ReplicaId("D"))

    /** [action] by [person], who has [seen] and sees a document with these [orders]. `null` if there is nothing to act on. */
    fun act(before: List<Done<D>>, seen: Int, view: D, orders: Orders, person: Int, action: Action, order: Order): Done<D>? {
        val stamp = before.size
        val had = Rule.left(before.received(seen).map { it.said })
        val (edit, said) = when (action) {
            is Action.Write -> resolve(action.path, orders)?.let { (go, path) ->
                Edit.Put(go, action.shape.json(stamp)) to Rule.write(stamp, path, action.shape.json(stamp), had)
            }
            is Action.Remove -> resolve(action.path, orders)?.let { (go, path) -> Edit.Remove(go) to Rule.remove(stamp, path, had) }
                ?.takeIf { it.second.takesAway.isNotEmpty() }
            is Action.Insert -> resolve(action.path, orders)?.let { (go, path) ->
                val list = orders[path].orEmpty()
                val index = minOf(action.before, list.size)
                order.agrees(list.subList(0, index) + stamp + list.subList(index, list.size))
                Edit.Insert(go, index, action.shape.json(stamp)) to
                    Rule.write(stamp, path + Step.Item(stamp), action.shape.json(stamp), had)
            }
        } ?: return null
        val delta = document.act(view, ids[person], edit) ?: return null
        findings.histories++
        if (said.facts.isNotEmpty() && before.any { it.person == person && it.action is Action.Remove }) findings.recreations++
        return Done(person, action, seen, said, delta)
    }

    private fun resolve(path: List<Way>, orders: Orders): Pair<List<Go>, List<Step>>? {
        val go = mutableListOf<Go>()
        val steps = mutableListOf<Step>()
        for (way in path) when (way) {
            is Way.Key -> { go += Go.Key(way.name); steps += Step.Key(way.name) }
            is Way.Nth -> {
                val list = orders[steps].orEmpty().ifEmpty { return null }
                val index = way.index % list.size
                val item = list[index] ?: return null
                go += Go.Index(index)
                steps += Step.Item(item)
            }
        }
        return go to steps
    }

    /** Compares what a reader with [received] has with the plain rule, and returns the order of its lists if it is right. */
    fun look(done: List<Done<D>>, received: Int, state: D, order: Order): Orders? {
        findings.readers++
        val left = Rule.left(done.received(received).map { it.said })
        val wanted = left.filter { it.kind == Kind.VALUE }.associate { fact ->
            fact.stamp to fact.path.map { if (it is Step.Key) it.name else ELEMENT }
        }
        val held = document.held(state)
        val view = Json.Object(document.view(state))
        val told = { "$done read with ${bitsOf(received)}: wanted $wanted, found $held as $view" }
        val lost = wanted.any { (stamp, place) -> held[stamp] != place }
        val ghost = held.any { (stamp, place) -> wanted[stamp] != place }
        if (lost) findings.lost += findings.note("lost", told)
        if (ghost) findings.ghosts += findings.note("ghost", told)
        val orders = mutableMapOf<List<Step>, List<Int?>>()
        val right = Wanted(left).matches(view, orders)
        if (!right && !lost && !ghost) findings.misread += findings.note("misread", told)
        if (!right || lost || ghost) return null
        if (!orders.values.map { order.agrees(it) }.all { it }) findings.reordered += findings.note("reordered", told)
        return orders
    }

    fun diverged(done: List<Done<D>>, received: Int) {
        findings.diverged += findings.note("diverged") { "$done read with ${bitsOf(received)}" }
    }
}

internal fun <D : Any> List<Done<D>>.received(mask: Int): List<Done<D>> = filter { mask and it.bit != 0 }

/** Whether a reader with [mask] also has all that the authors of those changes had. */
internal fun <D : Any> List<Done<D>>.isClosed(mask: Int): Boolean = received(mask).all { it.seen and mask == it.seen }

private fun <D : Any> List<Done<D>>.reached(person: Int): Int = filter { it.person == person }.fold(0) { mask, it -> mask or it.seen or it.bit }

/**
 * Every history of [length] actions by at most [people], and every way their changes can have
 * reached one another. Before each action its author has received any part of the others'
 * changes, in any order, and with [gaps] as a lossy link delivers them: a change may then come before
 * one that its author had built on. After each action, every possible reader is compared with [Rule].
 *
 * Nobody acts on a document that is already wrong. So the counts for a faulty type are of first faults.
 */
internal class HistorySearch<D : Any>(
    private val document: DocumentUnderTest<D>,
    private val alphabet: List<Action>,
    private val people: Int,
    private val length: Int,
    private val gaps: Boolean,
) {
    private val findings = Findings()
    private val judge = Judge(document, findings)

    /** What a reader with a set of changes has. [orders] is `null` for one that is wrong, or that cannot be. */
    private class Reader<D : Any>(val state: D, val orders: Orders?)

    fun run(): Findings {
        extend(emptyList(), listOf(Reader(document.empty, emptyMap())), Order())
        return findings
    }

    /** [readers] holds one for every part of what was [done], indexed by bit set. */
    private fun extend(done: List<Done<D>>, readers: List<Reader<D>>, order: Order) {
        if (done.size == length) return
        for (person in 0..minOf(done.maxOfOrNull { it.person + 1 } ?: 0, people - 1)) {
            val own = done.reached(person)
            forEachSubset(readers.lastIndex and own.inv()) { others ->
                val seen = own or others
                val reader = readers[seen]
                for (action in alphabet) {
                    val branch = order.copy()
                    val next = done + (judge.act(done, seen, reader.state, reader.orders ?: break, person, action, branch) ?: continue)
                    extend(next, readers + newReaders(next, readers, branch), branch)
                }
            }
        }
    }

    /** Every reader that has the newest change. */
    private fun newReaders(done: List<Done<D>>, before: List<Reader<D>>, order: Order): List<Reader<D>> {
        val newest = done.last()
        val states = before.map { document.join(it.state, newest.delta) }
        return states.mapIndexed { without, state ->
            val received = without or newest.bit
            if (!gaps && !done.isClosed(received)) return@mapIndexed Reader(state, null)
            val changes = done.received(received)
            // Without gaps, only a change that no other received one builds on can have come last.
            val inEveryOrder = changes.filter { last -> gaps || changes.none { it.seen and last.bit != 0 } }.all { last ->
                val rest = received and last.bit.inv()
                document.join(last.delta, if (rest < before.size) before[rest].state else states[rest and newest.bit.inv()]) == state
            }
            if (!inEveryOrder) judge.diverged(done, received)
            Reader(state, judge.look(done, received, state, order))
        }
    }
}

/**
 * Long histories, drawn at random: [actions] by [people], over nested objects and [lists]. What cannot be done, such as
 * a remove where nothing is, is drawn again. So [Findings.histories] tells how long they came out. After each action
 * three readers with a random part of the changes merge them in pairs, some of them twice.
 */
internal class RandomHistories<D : Any>(
    private val document: DocumentUnderTest<D>,
    private val people: Int,
    private val actions: Int,
    private val gaps: Boolean,
    private val lists: Boolean = true,
) {
    private val findings = Findings()
    private val judge = Judge(document, findings)

    fun run(seeds: IntRange): Findings {
        seeds.forEach { play(Random(it)) }
        return findings
    }

    private fun play(random: Random) {
        val done = mutableListOf<Done<D>>()
        val order = Order()
        repeat(actions) {
            val person = random.nextInt(people)
            val own = done.reached(person)
            val seen = own or part(done, random)
            val view = merged(done, seen, random)
            val orders = judge.look(done, seen, view, order) ?: return
            done += (1..DRAWS).firstNotNullOfOrNull { judge.act(done, seen, view, orders, person, action(random), order) } ?: return@repeat
            repeat(3) {
                val received = part(done, random)
                val state = merged(done, received, random)
                if (state != merged(done, received, random)) judge.diverged(done, received)
                judge.look(done, received, state, order) ?: return
            }
        }
    }

    private fun part(done: List<Done<D>>, random: Random): Int {
        var mask = done.filter { random.nextInt(3) != 0 }.fold(0) { mask, it -> mask or it.bit }
        if (!gaps) for (it in done.asReversed()) if (mask and it.bit != 0) mask = mask or it.seen
        return mask
    }

    private fun merged(done: List<Done<D>>, received: Int, random: Random): D {
        val parts = done.received(received).flatMap { if (random.nextInt(4) == 0) listOf(it.delta, it.delta) else listOf(it.delta) }
            .shuffled(random).toMutableList()
        while (parts.size > 1) parts += document.join(parts.removeAt(random.nextInt(parts.size)), parts.removeAt(random.nextInt(parts.size)))
        return parts.singleOrNull() ?: document.empty
    }

    private fun action(random: Random): Action {
        val path = mutableListOf<Way>(Way.Key(if (random.nextInt(4) == 0) "s" else "p"))
        while (path.size < 5 && random.nextInt(5) > 1) path += if (lists && random.nextBoolean()) Way.Nth(random.nextInt(8)) else Way.Key(if (random.nextBoolean()) "x" else "y")
        val shape = Shape.entries[random.nextInt(Shape.entries.size + 4) % Shape.entries.size]
            .let { if (random.nextInt(3) == 0 && (lists || it != Shape.LIST)) it else Shape.VALUE }
        return when (random.nextInt(10)) {
            in 0..2 -> Action.Write(path, shape)
            in 3..6 -> if (lists) Action.Insert(path, random.nextInt(6), shape) else Action.Write(path, shape)
            else -> Action.Remove(path)
        }
    }

    private companion object {
        const val DRAWS = 50
    }
}

private inline fun forEachSubset(mask: Int, body: (Int) -> Unit) {
    var subset = mask
    while (true) {
        body(subset)
        if (subset == 0) return
        subset = (subset - 1) and mask
    }
}

/** The sets of actions that the search draws from. */
internal object Alphabets {
    private val drop = Action.Remove(at("p"))

    /** A key, two fields under it, and removes of the whole key and of one field. */
    val fields: List<Action> = listOf(Action.Write(at("p", "q")), Action.Write(at("p", "v")), drop, Action.Remove(at("p", "q")))

    val list: List<Action> = listOf(
        Action.Insert(at("p"), 0), Action.Insert(at("p"), 1), Action.Insert(at("p"), LAST), Action.Remove(at("p", ELEMENT)), drop,
    )

    /** A list whose elements are changed in place, the last one too. */
    val edits: List<Action> = listOf(
        Action.Insert(at("p"), 0), Action.Insert(at("p"), 1), Action.Write(at("p", ELEMENT)),
        Action.Write(at("p") + Way.Nth(1)), Action.Remove(at("p", ELEMENT)), drop,
    )

    /** A plain value, an object and a list, all wanting the same key. */
    val kinds: List<Action> = listOf(
        Action.Write(at("p")), Action.Write(at("p"), Shape.EMPTY), Action.Write(at("p", "q")), Action.Insert(at("p"), LAST),
        Action.Write(at("p", ELEMENT)), Action.Remove(at("p", "q")), drop,
    )

    /** A list inside an object, and a value that wants the place of that object. */
    val listInObject: List<Action> = listOf(
        Action.Write(at("p")), Action.Insert(at("p", "l"), LAST), Action.Remove(at("p", "l", ELEMENT)), Action.Remove(at("p", "l")), drop,
    )

    /** Objects and lists inside a list. */
    val insideElements: List<Action> = listOf(
        Action.Insert(at("p"), 0, Shape.OBJECT), Action.Insert(at("p"), LAST, Shape.LIST), Action.Write(at("p", ELEMENT, "y")),
        Action.Insert(at("p", ELEMENT), 0), Action.Remove(at("p", ELEMENT, "x")), Action.Remove(at("p", ELEMENT, ELEMENT)),
        Action.Remove(at("p", ELEMENT)),
    )

    /** The sets for a document that has no lists: a value and an object at one key, and an object in an object. */
    val withoutLists: Map<String, List<Action>> = mapOf(
        "fields" to fields,
        "a value and an object at one key" to listOf(
            Action.Write(at("p")), Action.Write(at("p"), Shape.EMPTY), Action.Write(at("p"), Shape.OBJECT),
            Action.Write(at("p", "q")), Action.Remove(at("p", "q")), drop,
        ),
        "an object in an object" to listOf(
            Action.Write(at("p", "q")), Action.Write(at("p", "q", "v")), Action.Write(at("p", "q", "w")),
            Action.Remove(at("p", "q", "v")), Action.Remove(at("p", "q")), drop,
        ),
    )

    val all: Map<String, List<Action>> = mapOf(
        "fields" to fields, "list" to list, "edits" to edits, "kinds" to kinds, "list in object" to listInObject, "inside elements" to insideElements,
    )
}
