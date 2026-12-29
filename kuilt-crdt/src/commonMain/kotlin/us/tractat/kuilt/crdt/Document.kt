package us.tractat.kuilt.crdt

/**
 * What is inside a [JsonCrdt], written by path. Some friends keep one with a poll in it. Ann deletes the
 * poll and starts it again, while Bob votes in the old one. Both votes are there afterwards.
 *
 * **One history for the whole document, never reset.** That is what [CausalMap] gives, at every
 * depth. The design is `docs/architecture/json-document.md`, and #3126 the fault that it ends.
 *
 * **What somebody wrote is there if it reached you, unless a change by somebody whom it had
 * reached also reached you, and that change replaced or removed it.** So a [DocumentEdit.set] replaces all that
 * its author saw at the path, and a [DocumentEdit.remove] takes it away. What another person writes there
 * meanwhile stays, and only that.
 *
 * A [DocumentEdit] is the only way to write one. It gives the change alone, which names the places on the way
 * and what was written, and nothing that stands beside them.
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

internal fun topKey(path: List<PathStep>): String {
    require(path.isNotEmpty()) { "a path needs at least one step" }
    return when (val first = path.first()) {
        is PathStep.Key -> first.name
        is PathStep.Element -> throw IllegalArgumentException("a path starts with a key, as a document is an object: $first")
    }
}
