package us.tractat.kuilt.crdt

/**
 * Some writes by [replica] to [start], which travel as one [change].
 *
 * Each write changes the places on its own path and copies nothing else. That the change is right is checked once, for all of
 * them, in [CausalMap.changeTo].
 *
 * What is left for each write is a copy of the map of every object and list on its path, and [insert] also looks through all elements for the
 * one that comes next. So many inserts into one list still cost the square of their number: 1,000 took 0.08 s on a JVM, and 5,000 took 2.0 s.
 */
internal class DocumentEdit(private val start: Document, private val replica: ReplicaId) {
    private val minter = CausalMap.Minter(start.context, replica)
    private val retired = HashSet<Dot>()
    private val touched = LinkedHashSet<String>()

    /** What the document holds by now. It is for reading: its history is still that of [start]. */
    var now: Document = start
        private set

    /**
     * Put [content] at [path], in place of all that is there. Objects on the way are made if they are
     * missing, and take the place of a plain value or a list. An element that is changed stays where it is.
     *
     * @throws ElementGoneException if [path] leads through an element that is not there, or that an object hides.
     * @throws IllegalArgumentException if [path] is empty, or if [content] would be deeper than [MAX_DEPTH] or has a text with
     *   half a surrogate pair in it.
     */
    fun set(path: List<PathStep>, content: JsonContent): Unit = write(path) { place ->
        retire(place.dots)
        Written(build(content, path.size))
    }

    /**
     * Add an element with [content] to the list at [path], and return its position. It goes right behind the element at
     * [after], or where that one stood if it is gone by now. Without [after] it goes to the front. The list is made if
     * it is missing. It takes the place of a plain value or an object only without [after].
     *
     * A spot between two elements can run full, after some hundreds of elements that were each put right beside the last one.
     * Then nothing is changed, and [ListSpotFullException] says how to go on.
     *
     * @throws ListSpotFullException if the element would need a position of more than [MAX_HOPS] hops.
     * @throws ElementGoneException as [set] does.
     * @throws IllegalArgumentException as [set] does.
     */
    fun insert(path: List<PathStep>, after: Position?, content: JsonContent): Position {
        lateinit var added: Position
        write(path) { place ->
            // Whoever names an element had a list on the screen, and must not take away what stands in its place by now.
            if (after != null && place.shows != Kind.LIST && place.shows != null) throw ElementGoneException(ElementId(after))
            val next = place.elements.entries.keys.filter { after == null || it > after }.minOrNull()
            val (position, element) = element(content, path.size + 1, after, next)
            added = position
            throughList(place, position, element)
        }
        return added
    }

    /**
     * Take away what is at [path], and all that is under it. Where nothing is, nothing changes.
     *
     * The object or list around it stays, also if nothing is left in it. There is one exception: somebody took
     * that object or list away without having seen this part of it, so the part was all that still held it.
     *
     * @throws IllegalArgumentException if [path] is empty, or longer than [MAX_DEPTH].
     */
    fun remove(path: List<PathStep>): Unit = write(path) { place ->
        retire(place.dots)
        Written(DocumentNode(), put = false)
    }

    /** All that was written, as one change to the document at the start. */
    fun change(): Patch<Document> {
        val minted = minter.minted.toSet()
        return start.changeTo(touched.associateWith { now[it] }, minted, retired) { it.of(minted) }
    }

    /** What a place holds after a write. With [put] false the write only took something away. */
    private class Written(val node: DocumentNode, val put: Boolean = true)

    /** Either all of a write is made, or none of it. */
    private fun write(path: List<PathStep>, edit: Pen.(DocumentNode) -> Written) {
        requireAuthor(replica)
        requireDepth(path.size)
        path.forEach { if (it is PathStep.Key) requireText(it.name) }
        val key = topKey(path)
        val used = minter.minted.size
        val pen = Pen()
        val after = try {
            pen.within(now[key] ?: DocumentNode(), path.drop(1), edit)
        } catch (failure: Throwable) {
            // Nobody has seen these names, so the next write can have them.
            minter.takeBack(used)
            throw failure
        }
        retired += pen.gone
        touched += key
        now = now.reading(key, after.node)
    }

    /** What one write mints and takes away. */
    private inner class Pen {
        val gone = HashSet<Dot>()

        fun retire(dots: Set<Dot>) {
            gone += dots
        }

        /** Runs [edit] at the end of [path], and says on the way back up what [here] holds then. */
        fun within(here: DocumentNode, path: List<PathStep>, edit: Pen.(DocumentNode) -> Written): Written {
            val step = path.firstOrNull() ?: return edit(here)
            // Nobody sees an element under an object, so a write through it would take away an object that everybody sees.
            val next = here.at(step)?.takeIf { step is PathStep.Key || here.shows == Kind.LIST }
            val inner = within(next ?: DocumentNode(), path.drop(1), edit)
            // A remove writes nothing, so it changes nothing about the places on the way to it.
            if (!inner.put) return Written(if (next == null) here else here.with(step, inner.node), put = false)
            return when (step) {
                is PathStep.Key -> throughObject(here, step, inner.node)
                is PathStep.Element -> {
                    if (next == null) throw ElementGoneException(ElementId(step.position))
                    throughList(here, step.position, inner.node)
                }
            }
        }

        /** [inner] is written to a field [here]. So this place is an object from now on, and nothing else. */
        fun throughObject(here: DocumentNode, field: PathStep.Key, inner: DocumentNode): Written {
            retire(here.objects.dots)
            retire(here.values.dots)
            retire(here.listDots)
            return Written(DocumentNode(objects = DotSet(setOf(minter.mint())), fields = here.with(field, inner).fields))
        }

        /** The same for the element at [position] of a list. */
        fun throughList(here: DocumentNode, position: Position, inner: DocumentNode): Written {
            retire(here.lists.dots)
            retire(here.values.dots)
            retire(here.objectDots)
            return Written(DocumentNode(lists = DotSet(setOf(minter.mint())), elements = here.with(PathStep.Element(position), inner).elements))
        }

        /** [content] as a place that is [depth] deep. Each kind has its own function, so that a level needs little stack. */
        fun build(content: JsonContent, depth: Int): DocumentNode {
            requireDepth(depth)
            return when (content) {
                is JsonContent.Value -> value(content)
                is JsonContent.Object -> objectOf(content, depth)
                is JsonContent.List -> listOf(content, depth)
            }
        }

        private fun value(content: JsonContent.Value): DocumentNode {
            content.candidates.forEach { if (it is JsonValue.Str) requireText(it.value) }
            return DocumentNode(values = DotFun(content.candidates.mapTo(LinkedHashSet()) { usual(it) }.associateBy { minter.mint() }))
        }

        private fun objectOf(content: JsonContent.Object, depth: Int): DocumentNode {
            val here = DotSet(setOf(minter.mint()))
            val fields = LinkedHashMap<String, DocumentNode>()
            for ((name, each) in content.fields) {
                requireText(name)
                fields[name] = build(each, depth + 1)
            }
            return DocumentNode(objects = here, fields = DotMap(fields))
        }

        private fun listOf(content: JsonContent.List, depth: Int): DocumentNode {
            val elements = LinkedHashMap<Position, DocumentNode>()
            var last: Position? = null
            for (each in content.elements) {
                val (position, element) = element(each, depth + 1, last, null)
                elements[position] = element
                last = position
            }
            return DocumentNode(lists = DotSet(setOf(minter.mint())), elements = DotMap(elements))
        }

        /** A new element and its position, which is named by the first dot in the element. No other element of this list has that dot. */
        fun element(content: JsonContent, depth: Int, before: Position?, after: Position?): Pair<Position, DocumentNode> {
            val element = build(content, depth)
            return Position.between(before, after, element.dots.min()) to element
        }
    }
}

/** There are many NaNs, and only one of them has a written form. On native they are not equal to each other. */
private fun usual(value: JsonValue): JsonValue =
    if (value is JsonValue.Num && value.value.isNaN()) JsonValue.Num(Double.NaN) else value

/** This document with [node] under [key], or with nothing there if [node] is bottom. For reading only: the history is not touched. */
private fun Document.reading(key: String, node: DocumentNode): Document {
    val entries = keys.associateWithTo(LinkedHashMap()) { checkNotNull(this[it]) }
    if (node.isBottom) entries.remove(key) else entries[key] = node
    return CausalMap.checked(Causal(DotMap(entries), context))
}
