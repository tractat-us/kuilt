package us.tractat.kuilt.crdt

import us.tractat.kuilt.crdt.CausalMap.Change
import us.tractat.kuilt.crdt.CausalMap.Slot

/**
 * What is inside a [JsonCrdt], written by path. Some friends keep one with a poll in it. Ann deletes the
 * poll and starts it again, while Bob votes in the old one. Both votes are there afterwards.
 *
 * **One history for the whole document, never reset.** That is what [CausalMap] gives, at every
 * depth. The design is `docs/architecture/json-document.md`, and #3126 the fault that it ends.
 *
 * **What somebody wrote is there if it reached you, unless a change by somebody whom it had
 * reached also reached you, and that change replaced or removed it.** So a [set] replaces all that
 * its author saw at the path, and a [remove] takes it away. What another person writes there
 * meanwhile stays, and only that.
 *
 * Every write returns the change alone. It names the places on the way and what was written, and
 * nothing that stands beside them.
 */
internal typealias Document = CausalMap<String, DocumentNode>

/** One step on the way to a place in a [Document]. */
internal sealed interface PathStep {
    data class Key(val name: String) : PathStep

    /** An element of a list, by the position it was given. [DocumentNode.order] has them all. */
    data class Element(val position: Position) : PathStep
}

/**
 * [JsonCrdt.MAX_DEPTH]. No place in a document is deeper than this, whether a reader sees it or not.
 *
 * It can only change with the format's number. A device with little stack can so read and merge what any other writes.
 * Merging makes nothing deeper.
 */
internal const val MAX_DEPTH: Int = JsonCrdt.MAX_DEPTH

internal fun requireDepth(depth: Int) {
    require(depth <= MAX_DEPTH) { "a place $depth deep in a document, where $MAX_DEPTH is the most" }
}

/** Refuses half of a surrogate pair, which has no UTF-8. One target would write `?` for it, and another U+FFFD. */
internal fun requireText(text: String) {
    var index = 0
    while (index < text.length) {
        val pair = text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
        require(pair || !text[index].isSurrogate()) { "a text with half a character at $index" }
        index += if (pair) 2 else 1
    }
}

/**
 * Put [content] at [path], in place of all that is there. Objects on the way are made if they are
 * missing, and take the place of a plain value or a list. An element that is changed stays where it is.
 *
 * @throws ElementGoneException if [path] leads through an element that is not there, or that an object hides.
 * @throws IllegalArgumentException if [path] is empty, or if [content] would be deeper than [MAX_DEPTH] or has a text with
 *   half a surrogate pair in it.
 */
internal fun Document.set(replica: ReplicaId, path: List<PathStep>, content: JsonContent): Patch<Document> =
    change(replica, path) { Change(build(content, path.size), retired = store.dots) }

/**
 * Add an element with [content] to the list at [path]. It goes right behind the element at [after], or
 * where that one stood if it is gone by now. Without [after] it goes to the front. The list is made if
 * it is missing. It takes the place of a plain value or an object only without [after].
 *
 * A spot between two elements can run full, after some hundreds of elements that were each put right beside the last one.
 * Then nothing is changed, and [ListSpotFullException] says how to go on.
 *
 * @throws ListSpotFullException if the element would need a position of more than [MAX_HOPS] hops.
 * @throws ElementGoneException as [set] does.
 * @throws IllegalArgumentException as [set] does.
 */
internal fun Document.insert(replica: ReplicaId, path: List<PathStep>, after: Position?, content: JsonContent): Patch<Document> =
    change(replica, path) {
        // Whoever names an element had a list on the screen, and must not take away what stands in its place by now.
        if (after != null && store.shows != Kind.LIST && store.shows != null) throw ElementGoneException(ElementId(after))
        val next = store.order().firstOrNull { after == null || it > after }
        val (position, element) = element(content, path.size + 1, after, next)
        throughList(position, Change(element))
    }

/**
 * Take away what is at [path], and all that is under it. Where nothing is, nothing changes.
 *
 * The object or list around it stays, also if nothing is left in it. There is one exception: somebody took
 * that object or list away without having seen this part of it, so the part was all that still held it.
 *
 * @throws IllegalArgumentException if [path] is empty, or longer than [MAX_DEPTH].
 */
internal fun Document.remove(replica: ReplicaId, path: List<PathStep>): Patch<Document> =
    change(replica, path) { Change(DocumentNode(), retired = store.dots) }

/**
 * What a reader sees at [path], or `null` if nothing is there.
 *
 * @throws IllegalArgumentException if [path] is empty.
 */
internal fun Document.read(path: List<PathStep>): JsonContent? =
    shown(path)?.read()

/** The elements of the list that a reader sees at [path], first to last. There are none if they see something else. */
internal fun Document.elements(path: List<PathStep>): List<Position> =
    shown(path)?.takeIf { it.shows == Kind.LIST }?.order().orEmpty()

/** The place at [path], if a reader can get there. What stands under a list that an object hides is held, but not shown. */
private fun Document.shown(path: List<PathStep>): DocumentNode? =
    path.drop(1).fold(this[topKey(path)]) { node, step ->
        node?.takeIf { it.shows == if (step is PathStep.Key) Kind.OBJECT else Kind.LIST }?.at(step)
    }

/**
 * The most bytes that the name of an author has in UTF-8. It is part of the format, as [MAX_DEPTH] is.
 *
 * Names are compared over and over, so a long one makes a small message slow for whoever reads it.
 */
internal const val MAX_AUTHOR_BYTES: Int = 256

/** Refuses a name that others could not read back as it is, or that is longer than [MAX_AUTHOR_BYTES]. */
internal fun requireAuthor(author: ReplicaId) {
    require(author.value.isNotEmpty()) { "a device in a document needs a name, and two without one would take each other's writes for their own" }
    // Each character takes a byte at least. So a very long name is refused before it is turned into bytes.
    val bytes = if (author.value.length > MAX_AUTHOR_BYTES) author.value.length else author.value.encodeToByteArray().size
    require(bytes <= MAX_AUTHOR_BYTES) { "the name of a device has at least $bytes bytes, where $MAX_AUTHOR_BYTES is the most in a document" }
    requireText(author.value)
}

private fun topKey(path: List<PathStep>): String {
    require(path.isNotEmpty()) { "a path needs at least one step" }
    return when (val first = path.first()) {
        is PathStep.Key -> first.name
        is PathStep.Element -> throw IllegalArgumentException("a path starts with a key, as a document is an object: $first")
    }
}

private fun Document.change(
    replica: ReplicaId,
    path: List<PathStep>,
    edit: Slot<DocumentNode>.() -> Change<DocumentNode>,
): Patch<Document> {
    requireAuthor(replica)
    requireDepth(path.size)
    path.forEach { if (it is PathStep.Key) requireText(it.name) }
    return apply(replica, topKey(path), DocumentNode()) { slot -> slot.within(path.drop(1), edit) }
}

/** Runs [edit] at the end of [path], and says on the way back up what the change means for each place it passed. */
private fun Slot<DocumentNode>.within(
    path: List<PathStep>,
    edit: Slot<DocumentNode>.() -> Change<DocumentNode>,
): Change<DocumentNode> {
    val step = path.firstOrNull() ?: return edit()
    // Nobody sees an element under an object, so a write through it would take away an object that everybody sees.
    val next = store.at(step)?.takeIf { step is PathStep.Key || store.shows == Kind.LIST }
    val inner = narrow(next ?: DocumentNode()).within(path.drop(1), edit)
    // A remove writes nothing, so it says nothing about the places on the way to it.
    if (inner.store.isBottom) return Change(DocumentNode(), inner.retired)
    return when (step) {
        is PathStep.Key -> throughObject(step.name, inner)
        is PathStep.Element -> {
            if (next == null) throw ElementGoneException(ElementId(step.position))
            throughList(step.position, inner)
        }
    }
}

/** [inner] is a write to the field [name] here. So this place is an object from now on, and nothing else. */
private fun Slot<DocumentNode>.throughObject(name: String, inner: Change<DocumentNode>): Change<DocumentNode> = Change(
    DocumentNode(objects = DotSet(setOf(mint())), fields = DotMap(mapOf(name to inner.store))),
    retired = inner.retired + store.objects.dots + store.values.dots + store.listDots,
)

/** The same for the element at [position] of a list. */
private fun Slot<DocumentNode>.throughList(position: Position, inner: Change<DocumentNode>): Change<DocumentNode> = Change(
    DocumentNode(lists = DotSet(setOf(mint())), elements = DotMap(mapOf(position to inner.store))),
    retired = inner.retired + store.lists.dots + store.values.dots + store.objectDots,
)

/** [content] as a place that is [depth] deep. Each kind has its own function, so that a level needs little stack. */
private fun Slot<DocumentNode>.build(content: JsonContent, depth: Int): DocumentNode {
    requireDepth(depth)
    return when (content) {
        is JsonContent.Value -> value(content)
        is JsonContent.Object -> objectOf(content, depth)
        is JsonContent.List -> listOf(content, depth)
    }
}

private fun Slot<DocumentNode>.value(content: JsonContent.Value): DocumentNode {
    content.candidates.forEach { if (it is JsonValue.Str) requireText(it.value) }
    return DocumentNode(values = DotFun(content.candidates.mapTo(LinkedHashSet(), ::usual).associateBy { mint() }))
}

/** There are many NaNs, and only one of them has a written form. On native they are not equal to each other. */
private fun usual(value: JsonValue): JsonValue =
    if (value is JsonValue.Num && value.value.isNaN()) JsonValue.Num(Double.NaN) else value

private fun Slot<DocumentNode>.objectOf(content: JsonContent.Object, depth: Int): DocumentNode {
    val here = DotSet(setOf(mint()))
    val fields = LinkedHashMap<String, DocumentNode>()
    for ((name, each) in content.fields) {
        requireText(name)
        fields[name] = build(each, depth + 1)
    }
    return DocumentNode(objects = here, fields = DotMap(fields))
}

private fun Slot<DocumentNode>.listOf(content: JsonContent.List, depth: Int): DocumentNode {
    val elements = LinkedHashMap<Position, DocumentNode>()
    var last: Position? = null
    for (each in content.elements) {
        val (position, element) = element(each, depth + 1, last, null)
        elements[position] = element
        last = position
    }
    return DocumentNode(lists = DotSet(setOf(mint())), elements = DotMap(elements))
}

/** A new element and its position, which is named by the first dot in the element. No other element of this list has that dot. */
private fun Slot<DocumentNode>.element(content: JsonContent, depth: Int, before: Position?, after: Position?): Pair<Position, DocumentNode> {
    val element = build(content, depth)
    return Position.between(before, after, element.dots.min()) to element
}
