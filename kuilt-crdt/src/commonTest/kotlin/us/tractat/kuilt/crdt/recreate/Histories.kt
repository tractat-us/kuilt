package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.ReplicaId

/**
 * What somebody can do to a shared document. Every write carries a stamp of its own, so a reader
 * can tell which writes are still there.
 */
internal sealed interface Action {
    /** Put a value at [path], over whatever is there. */
    data class Write(val path: List<String>) : Action

    /** Take away [path] and all that is under it. */
    data class Remove(val path: List<String>) : Action

    /** Add an element to the list at [LIST]: at the front, or after the last one in sight. */
    data class Insert(val atFront: Boolean) : Action

    /** Change the value of the first element in sight. */
    data object EditFirst : Action

    /** Take the first element in sight out of the list. */
    data object RemoveFirst : Action

    /** Change nothing, but let the others know how much has arrived here. */
    data object Listen : Action

    /** Forget the places of removed elements that nobody can need any more. Nothing a reader sees may change. */
    data object CleanUp : Action
}

private val Action.writes: Boolean
    get() = this is Action.Write || this is Action.Insert || this == Action.EditFirst

/** The key that holds the list in the histories that use one. */
internal const val LIST: String = "p"

/** One document type under test. [D] is both a document and a change to one, as in every delta CRDT. */
internal interface DocumentUnderTest<D : Any> {
    val empty: D

    /**
     * What [action] by [replica] changes in [state], or `null` if there is nothing there to act on.
     * [others] is the document of each other person as it was when they last did something, which is
     * what they have told the rest about.
     */
    fun act(state: D, others: List<D>, replica: ReplicaId, action: Action, stamp: Int): D?

    fun join(left: D, right: D): D

    /** Where each value stands that the document still holds, by stamp. An element of a list is `#`. */
    fun places(state: D): Map<Int, List<String>>

    /** The stamps of the list's elements in the order a reader sees, or empty where the type has no list. */
    fun listOrder(state: D): List<Int> = emptyList()
}

/** One action in a history. [seen] is a bit set of the earlier actions its author had received. */
internal class Step<D : Any>(
    val replica: Int,
    val action: Action,
    val stamp: Int,
    val seen: Int,
    /** The stamps this action takes away: the ones its author could see, at the place it acted on. */
    val takesAway: Set<Int>,
    /** The list as its author saw it, with the new element where they put it. Empty unless this is an insert. */
    val seenOrder: List<Int>,
    val delta: D,
) {
    override fun toString(): String = "${"ABC"[replica]}#$stamp $action after ${bitsOf(seen)}"
}

internal fun bitsOf(mask: Int): List<Int> = (0 until Int.SIZE_BITS).filter { mask and (1 shl it) != 0 }

/** What a search found. [lost], [ghosts], [diverged] and [reordered] count (history, reader) pairs. */
internal class Findings {
    var histories: Int = 0
    var readers: Int = 0

    /** A write that no later action knew of is missing. */
    var lost: Int = 0

    /** A write is back, though an action that knew of it took it away. */
    var ghosts: Int = 0

    /** The same changes in another order gave another document. */
    var diverged: Int = 0

    /** An element is on the other side of one that its author had placed it beside. */
    var reordered: Int = 0

    /** Histories in which a key or an element was removed and then written again by the same person. */
    var recreations: Int = 0

    /** Clean-ups that had something to forget. */
    var cleanUps: Int = 0

    /** [lost], [ghosts], [diverged] and [reordered]. */
    val faults: List<Int> get() = listOf(lost, ghosts, diverged, reordered)

    val firstOf: MutableMap<String, String> = mutableMapOf()

    override fun toString(): String =
        "histories=$histories readers=$readers recreations=$recreations cleanUps=$cleanUps lost=$lost ghosts=$ghosts " +
            "diverged=$diverged reordered=$reordered $firstOf"
}

/**
 * Every history of [length] actions by at most [replicas] people, and every way their changes can
 * have reached one another. Before each action its author has received any subset of the others'
 * changes, in any order, and with [gaps] as a lossy link delivers them. After each action, a reader
 * holding any subset of the changes is compared with **the plain rule**:
 *
 * > A value is there if you received it, unless you also received an action by somebody who saw
 * > that value and replaced or removed it.
 *
 * [Step.takesAway] and [Step.seenOrder] are computed from the rule and the author's intent alone, never from the document, so a document that
 * loses a value cannot excuse itself. A document whose own view is already wrong is still asked to
 * act on it, which is what a person would do.
 */
internal class HistorySearch<D : Any>(
    private val document: DocumentUnderTest<D>,
    private val alphabet: List<Action>,
    private val replicas: Int,
    private val length: Int,
    /** Whether a change can arrive before one that its author had already received. */
    private val gaps: Boolean,
) {
    private val findings = Findings()
    private val ids = listOf(ReplicaId("A"), ReplicaId("B"), ReplicaId("C"))

    /** Where each stamp was written: a path, or the element that holds it. */
    private val places = arrayOfNulls<List<String>>(length)

    fun run(): Findings {
        extend(emptyList(), listOf(document.empty))
        return findings
    }

    /** [states] holds the document for every subset of the steps so far, indexed by bit set. */
    private fun extend(steps: List<Step<D>>, states: List<D>) {
        if (steps.size == length) return
        val stamp = steps.size
        val present = steps.maxOfOrNull { it.replica + 1 } ?: 0
        for (replica in 0..minOf(present, replicas - 1)) {
            val own = receivedBy(steps, replica)
            val rows = (0 until replicas).filter { it != replica }.map { states[receivedBy(steps, it)] }
            val others = states.lastIndex and own.inv()
            forEachSubset(others) { received ->
                val seen = own or received
                if (!gaps && !isClosed(steps, seen)) return@forEachSubset
                for (action in alphabet) {
                    val step = step(steps, states[seen], rows, replica, action, stamp, seen) ?: continue
                    val next = steps + step
                    findings.histories++
                    if (recreates(next)) findings.recreations++
                    extend(next, check(next, states))
                }
            }
        }
    }

    private fun receivedBy(steps: List<Step<D>>, replica: Int): Int =
        steps.filter { it.replica == replica }.fold(0) { mask, step -> mask or step.seen or (1 shl step.stamp) }

    private fun step(steps: List<Step<D>>, view: D, rows: List<D>, replica: Int, action: Action, stamp: Int, seen: Int): Step<D>? {
        val visible = expected(steps, seen)
        val order = document.listOrder(view)
        val (place, takesAway) = when (action) {
            is Action.Write -> action.path to visible.filterTo(mutableSetOf()) { related(placeOf(it), action.path) }
            is Action.Remove -> null to visible.filterTo(mutableSetOf()) { placeOf(it).startsWith(action.path) }
            is Action.Insert -> listOf(LIST, "#$stamp") to
                visible.filterTo(mutableSetOf()) { related(placeOf(it), listOf(LIST, "#$stamp")) }
            Action.EditFirst -> order.firstOrNull().let { first ->
                first?.let(::placeOf) to visible.filterTo(mutableSetOf()) { first != null && placeOf(it) == placeOf(first) }
            }
            Action.RemoveFirst -> null to visible.filterTo(mutableSetOf()) { stampIn ->
                order.firstOrNull()?.let { placeOf(stampIn) == placeOf(it) } ?: false
            }
            Action.Listen, Action.CleanUp -> null to emptySet<Int>()
        }
        val removes = action is Action.Remove || action == Action.RemoveFirst
        if (removes && takesAway.isEmpty()) return null
        val delta = document.act(view, rows, ids[replica], action, stamp) ?: return null
        if (action == Action.CleanUp) findings.cleanUps++
        places[stamp] = place
        val seenOrder = when {
            action !is Action.Insert -> emptyList()
            action.atFront -> listOf(stamp) + order
            else -> order + stamp
        }
        return Step(replica, action, stamp, seen, takesAway, seenOrder, delta)
    }

    /** Whether a reader with [received] also has all that the authors of those changes had. */
    private fun isClosed(steps: List<Step<D>>, received: Int): Boolean =
        steps.all { received and (1 shl it.stamp) == 0 || it.seen and received == it.seen }

    private fun placeOf(stamp: Int): List<String> = checkNotNull(places[stamp]) { "stamp $stamp wrote nothing" }

    /** The plain rule. */
    private fun expected(steps: List<Step<D>>, received: Int): Set<Int> {
        val delivered = steps.filter { received and (1 shl it.stamp) != 0 }
        val written = delivered.filter { it.action.writes }.map { it.stamp }
        return written.toSet() - delivered.flatMapTo(mutableSetOf()) { it.takesAway }
    }

    /** Checks every reader that holds the newest step, and returns the states of all readers. */
    private fun check(steps: List<Step<D>>, before: List<D>): List<D> {
        val newest = steps.last()
        val bit = 1 shl newest.stamp
        val after = before + before.map { document.join(it, newest.delta) }
        for (reader in bit until 2 * bit) {
            if (!gaps && !isClosed(steps, reader)) continue
            findings.readers++
            val state = after[reader]
            val wanted = expected(steps, reader)
            val held = document.places(state)
            val found = held.filterTo(mutableMapOf()) { (stamp, place) -> place == placeOf(stamp).map(::anyElement) }.keys
            if (!found.containsAll(wanted)) findings.lost += note("lost", steps, reader, "wanted $wanted, found $found")
            if (!wanted.containsAll(held.keys)) findings.ghosts += note("ghost", steps, reader, "wanted $wanted, found $held")
            // Without gaps, only a change that no other received one builds on can have come last.
            val received = steps.filter { reader and (1 shl it.stamp) != 0 }
            val inEveryOrder = received.filter { last -> gaps || received.none { it.seen and (1 shl last.stamp) != 0 } }.all { last ->
                document.join(last.delta, after[reader and (1 shl last.stamp).inv()]) == state
            }
            if (!inEveryOrder) findings.diverged += note("diverged", steps, reader, "")
            if (!keepsOrder(steps, reader, document.listOrder(state))) {
                findings.reordered += note("reordered", steps, reader, "found ${document.listOrder(state)}")
            }
        }
        return after
    }

    /** Removing the whole list takes its places with it, so such readers are left out here. */
    private fun keepsOrder(steps: List<Step<D>>, reader: Int, found: List<Int>): Boolean {
        val received = steps.filter { reader and (1 shl it.stamp) != 0 }
        if (received.any { it.action is Action.Remove || it.action is Action.Write }) return true
        return received.filter { it.action is Action.Insert && it.seen and reader == it.seen }.all { insert ->
            val common = insert.seenOrder.filter { it in found }
            val at = common.indexOf(insert.stamp)
            at < 0 || common.withIndex().all { (index, other) ->
                (index <= at || found.indexOf(other) > found.indexOf(insert.stamp)) &&
                    (index >= at || found.indexOf(other) < found.indexOf(insert.stamp))
            }
        }
    }

    private fun note(kind: String, steps: List<Step<D>>, reader: Int, detail: String): Int {
        findings.firstOf.getOrPut(kind) { "$steps read with ${bitsOf(reader)}: $detail" }
        return 1
    }

    private fun recreates(steps: List<Step<D>>): Boolean = steps.last().let { last ->
        last.action.writes && steps.dropLast(1).any { it.replica == last.replica && it.action is Action.Remove }
    }
}

private fun List<String>.startsWith(prefix: List<String>): Boolean = size >= prefix.size && subList(0, prefix.size) == prefix

private fun anyElement(step: String): String = if (step.startsWith("#")) "#" else step

/**
 * A write takes away what is at its place and under it, and whatever stops it from standing there:
 * a plain value where it needs an object or a list, or a list where it needs an object.
 */
private fun related(place: List<String>, written: List<String>): Boolean {
    val fork = place.zip(written).firstOrNull { (one, other) -> one != other } ?: return true
    return fork.first.startsWith("#") != fork.second.startsWith("#")
}

private inline fun forEachSubset(mask: Int, body: (Int) -> Unit) {
    var subset = mask
    while (true) {
        body(subset)
        if (subset == 0) return
        subset = (subset - 1) and mask
    }
}

/** The sets of actions that the searches draw from. */
internal object Alphabets {
    private val dropKey = Action.Remove(listOf(LIST))

    /** A key, two fields under it, and removes of the whole key and of one field. */
    val fields: List<Action> = listOf(
        Action.Write(listOf("p", "q")), Action.Write(listOf("p", "v")), dropKey, Action.Remove(listOf("p", "q")),
    )
    val list: List<Action> = listOf(Action.Insert(atFront = true), Action.Insert(atFront = false), Action.RemoveFirst, dropKey)

    /** A plain value, an object and a list, all wanting the same key. */
    val kinds: List<Action> = listOf(
        Action.Write(listOf("p")), Action.Write(listOf("p", "q")), Action.Insert(atFront = false), Action.EditFirst, dropKey,
    )
    val cleanUp: List<Action> =
        listOf(Action.Insert(atFront = true), Action.Insert(atFront = false), Action.RemoveFirst, Action.Listen, Action.CleanUp)
}
