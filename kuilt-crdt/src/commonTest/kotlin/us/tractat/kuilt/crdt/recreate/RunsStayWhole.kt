package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.Document
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random

/** Any list that several people can change at once. [L] is the whole list, as one of them has it. */
internal interface ListUnderTest<L> {
    val empty: L
    fun insert(list: L, author: ReplicaId, index: Int, value: Int): L
    fun remove(list: L, author: ReplicaId, index: Int): L
    fun merge(left: L, right: L): L
    fun read(list: L): List<Int>

    /** What arrives of [list] over a link that loses changes. A type that always sends whole lists loses none. */
    fun part(list: L, random: Random): L = list
}

internal enum class Typing { FORWARDS, BACKWARDS, ANY_ORDER }

/** How many of [runs] had something in them that their author had not seen. */
internal data class Mixed(val runs: Int, val withAnotherRun: Int, val withAnotherElement: Int, val first: String?)

/**
 * Whether what somebody types in one go stays in one piece. It rests on [ListUnderTest] alone, so every list type can use it.
 *
 * Three people first change a list at random. Then each types [length] elements at one spot,
 * without hearing of the others. If [together], they have all seen the same by then, and choose the same spot.
 * If not, each has seen some part of what the others did, and they choose spots by themselves.
 */
internal class RunsStayWhole<L>(private val type: ListUnderTest<L>, private val together: Boolean, private val length: Int = 4) {
    private val people = listOf(ReplicaId("A"), ReplicaId("B"), ReplicaId("C"))
    private var next = 0

    fun play(typing: Typing, seeds: IntRange): Mixed {
        var byRun = 0
        var byElement = 0
        var first: String? = null
        for (seed in seeds) {
            val random = Random(seed)
            val before = start(random)
            val spot = random.nextInt(type.read(before[0]).size + 1)
            val runs = mutableListOf<Set<Int>>()
            val after = before.mapIndexed { person, list ->
                val from = next
                val at = if (together) spot else random.nextInt(type.read(list).size + 1)
                typed(list, person, at, typing, random).also { runs += (from until next).toSet() }
            }
            val all = type.read(after.reduce(type::merge))
            for (run in runs) {
                val inside = all.subList(all.indexOfFirst { it in run }, all.indexOfLast { it in run } + 1) - run
                val mixed = inside.any { guest -> runs.any { guest in it } }
                if (mixed) byRun++ else if (inside.isNotEmpty()) byElement++
                if (inside.isNotEmpty() && first == null) first = "seed $seed: $runs from ${before.map(type::read)} read as $all"
            }
        }
        return Mixed(seeds.count() * people.size, byRun, byElement, first)
    }

    /**
     * The same while the three type at once, each beside what they typed last, and hear of each other as they go. Counts
     * the lists in which a run has something in it. Who starts inside the run of another is left out: that is their wish.
     * For [Typing.ANY_ORDER], each of the three types forwards or backwards, whichever they like.
     */
    fun playWhileHearing(typing: Typing, seeds: IntRange): Int = seeds.count { seed ->
        val random = Random(seed)
        val lists = start(random).toMutableList()
        val runs = List(people.size) { mutableListOf<Int>() }
        val forwards = people.map { if (typing == Typing.ANY_ORDER) random.nextBoolean() else typing == Typing.FORWARDS }
        while (runs.any { it.size < length }) {
            val person = people.indices.filter { runs[it].size < length }.random(random)
            if (random.nextBoolean()) lists[person] = type.merge(lists[person], lists[random.nextInt(people.size)])
            val seen = type.read(lists[person])
            val last = seen.indexOf(runs[person].lastOrNull())
            val at = if (last < 0) random.nextInt(seen.size + 1) else if (forwards[person]) last + 1 else last
            val splits = at in 1 until seen.size && runs.any { seen[at - 1] in it && seen[at] in it }
            if (last < 0 && splits) continue
            runs[person] += next
            lists[person] = type.insert(lists[person], people[person], at, next++)
        }
        val all = type.read(lists.reduce(type::merge))
        runs.any { run -> all.subList(all.indexOfFirst { it in run }, all.indexOfLast { it in run } + 1).any { it !in run } }
    }

    private fun start(random: Random): List<L> {
        val lists = MutableList(people.size) { type.empty }
        repeat(random.nextInt(14)) {
            val person = random.nextInt(people.size)
            if (random.nextInt(3) == 0) lists[person] = type.merge(lists[person], type.part(lists[random.nextInt(people.size)], random))
            val size = type.read(lists[person]).size
            lists[person] = if (size > 1 && random.nextInt(4) == 0) type.remove(lists[person], people[person], random.nextInt(size))
            else type.insert(lists[person], people[person], random.nextInt(size + 1), next++)
        }
        return if (together) lists.reduce(type::merge).let { all -> lists.map { all } } else lists
    }

    private fun typed(list: L, person: Int, at: Int, typing: Typing, random: Random): L = (0 until length).fold(list) { sofar, count ->
        val index = when (typing) {
            Typing.FORWARDS -> count
            Typing.BACKWARDS -> 0
            Typing.ANY_ORDER -> random.nextInt(count + 1)
        }
        type.insert(sofar, people[person], at + index, next++)
    }
}

/** The list in a [StoredDocument]. */
internal object StoredList : ListUnderTest<Document> {
    private val path = listOf(Go.Key("p"))
    override val empty: Document = StoredDocument.empty
    override fun insert(list: Document, author: ReplicaId, index: Int, value: Int): Document = list.piece(inserted(list, author, index, value))
    override fun remove(list: Document, author: ReplicaId, index: Int): Document = list.piece(removed(list, author, index))
    override fun merge(left: Document, right: Document): Document = left.piece(right)
    override fun read(list: Document): List<Int> =
        (StoredDocument.view(list)["p"] as Json.List?)?.elements.orEmpty().map { stampOf((it as Json.Value).candidates.single()) }

    fun inserted(list: Document, author: ReplicaId, index: Int, value: Int): Document =
        StoredDocument.act(list, author, Edit.Insert(path, index, stamped(value)))
    fun removed(list: Document, author: ReplicaId, index: Int): Document = StoredDocument.act(list, author, Edit.Remove(path + Go.Index(index)))
}

/** The same list as the changes that somebody has, some of which may be missing though others build on them. */
internal object StoredListWithGaps : ListUnderTest<Set<Document>> {
    override val empty: Set<Document> = emptySet()
    override fun insert(list: Set<Document>, author: ReplicaId, index: Int, value: Int): Set<Document> =
        list + StoredList.inserted(whole(list), author, index, value)
    override fun remove(list: Set<Document>, author: ReplicaId, index: Int): Set<Document> = list + StoredList.removed(whole(list), author, index)
    override fun merge(left: Set<Document>, right: Set<Document>): Set<Document> = left + right
    override fun read(list: Set<Document>): List<Int> = StoredList.read(whole(list))
    override fun part(list: Set<Document>, random: Random): Set<Document> = list.filterTo(mutableSetOf()) { random.nextInt(3) != 0 }
    private fun whole(changes: Set<Document>): Document = changes.fold(StoredList.empty, Document::piece)
}
