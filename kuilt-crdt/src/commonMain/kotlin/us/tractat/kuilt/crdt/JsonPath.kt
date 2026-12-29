package us.tractat.kuilt.crdt

/**
 * The way to a place in a [JsonCrdt]: a top-level key, then keys of objects and elements of lists.
 *
 * ```
 * JsonPath("venues") / id / "price"
 * ```
 *
 * A list element is named by its [ElementId], and never by its index, which moves when somebody adds or removes another.
 */
public class JsonPath private constructor(internal val steps: List<PathStep>) {

    /** The way to a top-level [key]. */
    public constructor(key: String) : this(listOf(PathStep.Key(key)))

    /** From here on to the field [key] of an object. */
    public operator fun div(key: String): JsonPath = JsonPath(steps + PathStep.Key(key))

    /** From here on to the element [id] of a list. */
    public operator fun div(id: ElementId): JsonPath = JsonPath(steps + PathStep.Element(id.position))

    override fun equals(other: Any?): Boolean = other is JsonPath && steps == other.steps
    override fun hashCode(): Int = steps.hashCode()

    /** For logs and messages. */
    override fun toString(): String = steps.joinToString("/") {
        when (it) {
            is PathStep.Key -> it.name
            is PathStep.Element -> ElementId(it.position).toString()
        }
    }
}

/**
 * Which element of a list in a [JsonCrdt] is meant. An element keeps its id for as long as it is there, whatever is written in it
 * and whatever happens around it, and all devices have the same one. [JsonCrdt.elements] gives the ids of a list.
 *
 * It also holds where the element stands. So something can still be put right after an element that is gone by now, as
 * [JsonEditor.insert] says. An id means something only for the list that it came from. With that of another list, `insert` gives no
 * error, and the element lands somewhere.
 *
 * **It has no text or byte form.** An app that tells other devices which element somebody is looking at would need one. It
 * would be a format of its own, to be kept like that of the document, so it is left out until somebody asks for it.
 */
public class ElementId internal constructor(internal val position: Position) {
    override fun equals(other: Any?): Boolean = other is ElementId && position == other.position
    override fun hashCode(): Int = position.hashCode()

    /** Who added the element, and a number. For logs and messages only: nothing can be made from it. */
    override fun toString(): String = position.way.last.let { "[${it.author.value}#${it.seq}]" }
}
