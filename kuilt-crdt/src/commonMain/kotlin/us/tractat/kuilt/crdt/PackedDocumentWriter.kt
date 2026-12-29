package us.tractat.kuilt.crdt

/**
 * Lays out the numbers of a [PackedDocument]. In order:
 *
 * ```
 * document  each author's history, then the top-level fields
 * history   the last number up to which all were seen; how many runs beyond it; the runs
 * run       how many numbers are left out before it; its length less 1; if that is not 0, its step less 1
 * fields    how many; for each, sorted by key: the key as a text, and the place
 * place     which kinds are there, as v + 3o + 9l; then each kind that is:
 *   v       0 no value, 1 one, 2 a count first; then dot and value for each
 *   o       0 no object, 1 one dot, 2 a count of dots first; then the dots, then the fields
 *   l       the same for a list; then the dots, then how many elements; for each, in their order: the position, and the place
 * position  hops shared with the element before; how many more; its age, less that of the one before; the hops
 * hop       2 x author, + 1 if left; its run, less that of the hop before in this list; its number
 * dot       the author; its number
 * value     0 null, 1 false, 2 true, 3 and a text, 4 and a whole number, 5 and the bits of any other number;
 *           6 and above, for a kind that a later version adds: how many numbers, how many texts, the numbers, the texts
 * text      0 the next one that is new, or else 1 + the index of one that was there before
 * ```
 *
 * The number of a dot or a hop is written less the last one of that author, as what is written in one go stands together.
 *
 * The numbers of a value of kind 6 and above stand for themselves, and refer to nothing outside it. A text that it refers to is
 * among its texts. So a build that does not know the kind can write it again as it was.
 */
internal class PackedDocumentWriter(document: Document) {
    private val numbers = mutableListOf<Long>()
    private val texts = LinkedHashMap<String, Int>()
    private val authors: Map<ReplicaId, Int>
    private val last: LongArray

    init {
        val named = (document.context.vv.keys + document.context.cloud.map { it.replica }).toMutableSet()
        document.causal.store.entries.values.forEach { authorsOf(it, named) }
        authors = named.sorted().withIndex().associate { (index, author) -> author to index }
        last = LongArray(authors.size)
        history(document.context)
        fields(document.causal.store)
    }

    val packed: PackedDocument = PackedDocument(authors.keys.toList(), numbers.toLongArray(), texts.keys.toList())

    /** All who are named at this place or below: also in the hops of a position, whose author may not be in the history of a change. */
    private fun authorsOf(node: DocumentNode, into: MutableSet<ReplicaId>) {
        listOf(node.values.dots, node.objects.dots, node.lists.dots).forEach { dots -> dots.mapTo(into) { it.replica } }
        node.fields.entries.values.forEach { authorsOf(it, into) }
        var before: Way? = null
        for ((position, element) in node.elements.entries) {
            position.way.after(before).mapTo(into) { it.author }
            authorsOf(element, into)
            before = position.way
        }
    }

    private fun history(context: DotContext) {
        val beyond = context.cloud.groupBy({ it.replica }, { it.seq })
        for (author in authors.keys) {
            val frontier = context.vv[author] ?: 0
            write(frontier)
            runs(beyond[author].orEmpty().sorted(), frontier)
        }
    }

    private fun runs(seqs: List<Long>, frontier: Long) {
        val count = numbers.size
        write(0)
        // The number right after the frontier is not in the cloud, or it would be in the frontier.
        var free = frontier + 2
        var start = 0
        while (start < seqs.size) {
            val step = if (start + 1 < seqs.size) seqs[start + 1] - seqs[start] else 1
            var end = start + 1
            while (end < seqs.size && end - start < LONGEST_RUN && seqs[end] - seqs[end - 1] == step) end++
            write(seqs[start] - free, end - start - 1L)
            if (end - start > 1) write(step - 1)
            free = seqs[end - 1] + 1
            start = end
            numbers[count]++
        }
    }

    private fun fields(fields: DotMap<String, DocumentNode>) {
        write(fields.entries.size)
        for (key in fields.entries.keys.sorted()) {
            text(key)
            place(fields.entries.getValue(key))
        }
    }

    private fun place(node: DocumentNode) {
        val values = minOf(node.values.values.size, SEVERAL)
        val objects = kind(node.objects, node.fields)
        val lists = kind(node.lists, node.elements)
        write(values + KINDS * (objects + KINDS * lists))
        if (values == SEVERAL) write(node.values.values.size)
        for ((dot, value) in node.values.values.entries.sortedBy { it.key }) {
            dot(dot)
            value(value)
        }
        if (objects != NONE) {
            dots(objects, node.objects)
            fields(node.fields)
        }
        if (lists != NONE) {
            dots(lists, node.lists)
            elements(node)
        }
    }

    private fun kind(dots: DotSet, below: DotMap<*, *>): Int = when {
        dots.dots.size == 1 -> ONE
        dots.dots.isEmpty() && below.entries.isEmpty() -> NONE
        else -> SEVERAL
    }

    private fun dots(kind: Int, set: DotSet) {
        if (kind == SEVERAL) write(set.dots.size)
        set.dots.sorted().forEach(::dot)
    }

    private fun elements(node: DocumentNode) {
        write(node.elements.entries.size)
        var before: Position? = null
        var run = 0L
        for (position in node.order()) {
            val hops = position.way.after(before?.way)
            write(position.way.size - hops.size, hops.size)
            write(position.age - (before?.age ?: 0))
            for (hop in hops) {
                val author = authors.getValue(hop.author)
                write(2 * author + if (hop.left) 1 else 0)
                write(hop.run - run)
                number(author, hop.seq)
                run = hop.run
            }
            place(node.elements.entries.getValue(position))
            before = position
        }
    }

    /** The hops of this way that it does not share with [before]. */
    private fun Way.after(before: Way?): List<Hop> {
        val shared = before?.let(::sharedWith) ?: 0
        return generateSequence(this) { it.before }.takeWhile { it.size > shared }.map { it.last }.toList().asReversed()
    }

    private fun dot(dot: Dot) {
        val author = authors.getValue(dot.replica)
        write(author)
        number(author, dot.seq)
    }

    private fun number(author: Int, seq: Long) {
        write(seq - last[author])
        last[author] = seq
    }

    private fun value(value: JsonValue): Unit = when (value) {
        JsonValue.Null -> write(NULL)
        is JsonValue.Bool -> write(if (value.value) TRUE else FALSE)
        is JsonValue.Str -> {
            write(TEXT)
            text(value.value)
        }
        is JsonValue.Num -> {
            val whole = value.value.wholeOrNull()
            write(if (whole != null) WHOLE else BITS)
            write(whole ?: value.value.toBits())
        }
        is JsonValue.Newer -> {
            write(value.kind, value.numbers.size.toLong(), value.texts.size.toLong())
            value.numbers.forEach { write(it) }
            value.texts.forEach(::text)
        }
    }

    private fun text(text: String) {
        val known = texts[text]
        write(if (known == null) 0 else known + 1)
        if (known == null) texts[text] = texts.size
    }

    private fun write(vararg all: Int) = all.forEach { numbers += it.toLong() }
    private fun write(vararg all: Long) = all.forEach { numbers += it }

    internal companion object {
        const val NONE = 0
        const val ONE = 1
        const val SEVERAL = 2

        /** How many of [NONE], [ONE] and [SEVERAL] there are. */
        const val KINDS = 3

        const val NULL = 0L
        const val FALSE = 1L
        const val TRUE = 2L
        const val TEXT = 3L
        const val WHOLE = 4L
        const val BITS = 5L

        /** The first kind of value that this version does not know. */
        const val NEWER = 6L

        /** Three bytes can claim no more dots than this, so that a small message cannot claim a great many. */
        const val LONGEST_RUN = 8
    }
}

private const val BIGGEST_WHOLE = 1L shl 53

/** This number as a `Long`, if it is a whole one that a `Double` holds exactly. Not for -0.0, which is another value than 0. */
internal fun Double.wholeOrNull(): Long? =
    toLong().takeIf { it in -BIGGEST_WHOLE..BIGGEST_WHOLE && it.toDouble().toBits() == toBits() }
