package us.tractat.kuilt.crdt

import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.BITS
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.FALSE
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.KINDS
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.LONGEST_RUN
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.NONE
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.NULL
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.SEVERAL
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.TEXT
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.TRUE
import us.tractat.kuilt.crdt.PackedDocumentWriter.Companion.WHOLE
import us.tractat.kuilt.math.plusOrNull

/**
 * Reads what [PackedDocumentWriter] wrote, which may come from anybody. Every rule of a document is checked on the way, in one
 * pass, before what breaks it is built. The rules that [CausalMap.decoded] checks are among them.
 */
internal class PackedDocumentReader(private val packed: PackedDocument) {
    private val numbers = packed.numbers
    private val authors = packed.authors
    private var at = 0
    private var newTexts = 0
    private val last = LongArray(authors.size)
    private val named = BooleanArray(authors.size)
    private val seen = HashSet<Dot>()

    private val history: DotContext

    val document: Document

    init {
        Rising<ReplicaId>("the authors").let { rising -> authors.forEach(rising::next) }
        require(packed.texts.size == packed.texts.toSet().size) { "a document names each text once" }
        packed.texts.forEach(::requireText)
        history = history()
        document = CausalMap.checked(Causal(fields(depth = 1), history))
        require(at == numbers.size) { "a document with ${numbers.size - at} numbers too many" }
        require(newTexts == packed.texts.size) { "a document with ${packed.texts.size - newTexts} texts that it does not use" }
        named.forEachIndexed { index, used -> require(used) { "a document names ${authors[index].value}, who has no part in it" } }
    }

    private fun history(): DotContext {
        val vv = HashMap<ReplicaId, Long>()
        val cloud = LinkedHashSet<Dot>()
        authors.forEachIndexed { index, author ->
            val frontier = amount()
            if (frontier > 0) vv[author] = frontier
            val runs = count()
            var free = frontier
            repeat(runs) { run ->
                // The first number after the frontier would be in the frontier.
                var seq = sum(sum(free, amount()), if (run == 0) 2 else 1)
                val more = amount()
                require(more < LONGEST_RUN) { "a run of ${more + 1} dots, where $LONGEST_RUN is the most" }
                val step = if (more > 0) sum(amount(), 1) else 0
                cloud += Dot(author, seq)
                repeat(more.toInt()) {
                    seq = sum(seq, step)
                    cloud += Dot(author, seq)
                }
                free = seq
            }
            named[index] = frontier > 0 || runs > 0
        }
        return DotContext.fromParts(vv, cloud)
    }

    private fun fields(depth: Int): DotMap<String, DocumentNode> {
        val fields = LinkedHashMap<String, DocumentNode>()
        val keys = Rising<String>("the keys of an object")
        repeat(count()) {
            val key = keys.next(text())
            fields[key] = place(depth)
        }
        return DotMap(fields)
    }

    private fun place(depth: Int): DocumentNode {
        requireDepth(depth)
        val kinds = amount()
        require(kinds in 1 until KINDS * KINDS * KINDS) { if (kinds == 0L) "an empty place" else "a place of unknown kind $kinds" }
        val values = values((kinds % KINDS).toInt())
        val objects = (kinds / KINDS % KINDS).toInt()
        val objectDots = dots(objects)
        val fields = if (objects == NONE) DotMap() else fields(depth + 1)
        val lists = (kinds / KINDS / KINDS).toInt()
        val listDots = dots(lists)
        val elements = if (lists == NONE) DotMap() else elements(depth + 1)
        // Content can be there without a dot of the object or list around it, but then something has to be.
        require(objects == NONE || objectDots.isNotEmpty() || fields.entries.isNotEmpty()) { "an object that nobody wrote" }
        require(lists == NONE || listDots.isNotEmpty() || elements.entries.isNotEmpty()) { "a list that nobody wrote" }
        return DocumentNode(DotFun(values), DotSet(objectDots), fields, DotSet(listDots), elements)
    }

    /** How many dots there are of a kind. One is never written as a count. */
    private fun howMany(kind: Int): Int =
        if (kind == SEVERAL) count().also { require(it != 1) { "a single dot is written without a count" } } else kind

    private fun values(kind: Int): Map<Dot, JsonValue> {
        val count = howMany(kind)
        require(kind != SEVERAL || count > 1) { "a count of values, and there are none" }
        val values = LinkedHashMap<Dot, JsonValue>()
        val rising = Rising<Dot>("the dots of a place")
        repeat(count) { values[rising.next(dot())] = value() }
        return values
    }

    private fun dots(kind: Int): Set<Dot> {
        val rising = Rising<Dot>("the dots of a place")
        return List(howMany(kind)) { rising.next(dot()) }.toSet()
    }

    private fun elements(depth: Int): DotMap<Position, DocumentNode> {
        val elements = LinkedHashMap<Position, DocumentNode>()
        val positions = Positions()
        repeat(count()) {
            val position = positions.next()
            elements[position] = place(depth)
        }
        return DotMap(elements)
    }

    /** The positions of one list. They are read apart from [elements], which so needs little stack for each list inside a list. */
    private inner class Positions {
        private val rising = Rising<Position>("the elements of a list")
        private var before: Position? = null
        private var run = 0L

        fun next(): Position {
            val known = before?.hops.orEmpty()
            val same = amount()
            val more = amount()
            require(same <= known.size) { "a position shares $same hops with one of ${known.size}" }
            requireHops(sum(same, more))
            val age = sum(before?.age ?: 0, number())
            // The hops that two positions share are the same objects, so comparing them later is quick.
            val hops = ArrayList<Hop>((same + more).toInt()).apply { addAll(known.subList(0, same.toInt())) }
            repeat(more.toInt()) { hops += hop() }
            require(more == 0L || same.toInt() == known.size || known[same.toInt()] != hops[same.toInt()]) { "a position shares more hops than it says" }
            return rising.next(Position(hops, age)).also { before = it }
        }

        private fun hop(): Hop {
            val side = amount()
            run = sum(run, number())
            val (author, seq) = numbered(side / 2)
            return Hop(left = side % 2 == 1L, author, run, seq)
        }
    }

    private fun dot(): Dot {
        val (author, seq) = numbered(number())
        val dot = Dot(author, seq)
        require(history.contains(dot)) { "a document holds only dots of its history, and not $dot" }
        require(seen.add(dot)) { "a document holds each dot once, and $dot twice" }
        return dot
    }

    private fun numbered(author: Long): Pair<ReplicaId, Long> {
        require(author in authors.indices) { "no author $author in a document of ${authors.size}" }
        val index = author.toInt()
        named[index] = true
        last[index] = sum(last[index], number())
        return authors[index] to last[index]
    }

    private fun value(): JsonValue = when (val kind = amount().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) {
        NULL -> JsonValue.Null
        FALSE -> JsonValue.Bool(false)
        TRUE -> JsonValue.Bool(true)
        TEXT -> JsonValue.Str(text())
        WHOLE -> number().let { whole ->
            JsonValue.Num(whole.toDouble()).also { require(it.value.wholeOrNull() == whole) { "no number is written as the whole $whole" } }
        }
        BITS -> number().let { bits ->
            JsonValue.Num(Double.fromBits(bits)).also { require(it.value.wholeOrNull() == null && it.value.toBits() == bits) { "no number is written as the bits $bits" } }
        }
        else -> throw IllegalArgumentException("a value of unknown kind $kind")
    }

    private fun text(): String {
        val index = amount()
        val which = if (index == 0L) newTexts++.toLong() else index - 1
        require(which < newTexts && which < packed.texts.size) { "no text $which in a document" }
        return packed.texts[which.toInt()]
    }

    private fun number(): Long {
        require(at < numbers.size) { "a document that is cut short" }
        return numbers[at++]
    }

    /** A number that is never negative. */
    private fun amount(): Long = number().also { require(it >= 0) { "a negative number $it" } }

    /** How many of something follow. Each takes a number at least, so a false count is found before anything is made for it. */
    private fun count(): Int = amount().also { require(it <= numbers.size - at) { "$it announced, and only ${numbers.size - at} numbers follow" } }.toInt()

    private fun sum(first: Long, second: Long): Long =
        requireNotNull(first.plusOrNull(second)) { "a number past the highest one" }

    /** Takes one thing after another, each of which has to come after the one before. So none of them can come twice. */
    private class Rising<T : Comparable<T>>(private val what: String) {
        private var before: T? = null

        fun next(one: T): T {
            require(before.let { it == null || it < one }) { "$what are not in order" }
            before = one
            return one
        }
    }
}
