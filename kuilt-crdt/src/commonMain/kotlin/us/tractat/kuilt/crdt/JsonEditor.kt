package us.tractat.kuilt.crdt

/**
 * What the block of a [JsonCrdt.edit] writes with. What it reads is the document as it is by then, with all that the block has
 * written so far.
 *
 * A write that throws changes nothing. If the block catches that, what it wrote before stays, and it can go on.
 *
 * It ends with the block. A use after that throws an [IllegalStateException], because the change has left by then.
 *
 * **Use it only on the thread that runs the block.** On another one a write can get lost without an error, also after the block.
 */
public class JsonEditor internal constructor(replica: ReplicaId, document: Document) {
    private val edit = DocumentEdit(document, replica)
    private var ended = false

    /** [JsonCrdt.content]. */
    public val content: JsonContent.Object get() = read { content }

    /** What stands at the top-level [key], or `null` if nothing does. */
    public operator fun get(key: String): JsonContent? = read { get(key) }

    /** What stands at [path], or `null` if nothing does. */
    public operator fun get(path: JsonPath): JsonContent? = read { get(path) }

    /** [JsonCrdt.elements]. */
    public fun elements(path: JsonPath): List<ElementId> = read { elements(path) }

    /**
     * Put [content] at [path], in place of all that is there.
     *
     * Objects on the way are made if they are missing, and take the place of a plain value or a list. An element that is written stays
     * where it is.
     *
     * **An app has to expect [ElementGoneException].** Somebody else can remove an element after the user saw it and before
     * their tap arrives here.
     *
     * @throws ElementGoneException if [path] leads to or through an element that is not there, or that nobody sees because an
     *   object has taken the place of its list.
     * @throws IllegalArgumentException if [content] would be deeper than [JsonCrdt.MAX_DEPTH], a text or key has half a surrogate
     *   pair in it, or the id of the replica that edits is empty or longer than 256 bytes.
     */
    public fun set(path: JsonPath, content: JsonContent) {
        open().set(path.steps, content)
    }

    /**
     * Add an element with [content] to the list at [path], right after the element [after], and return its id. With `null`
     * it goes to the front, and with the last of [elements] to the end:
     *
     * ```
     * insert(path, after = elements(path).lastOrNull(), content)
     * ```
     *
     * If [after] is gone by now, the new element goes where that one stood. That holds until somebody [set]s the whole list again: all its
     * elements are new then, and an older id says nothing about where they stand. So read [elements] again after that.
     *
     * The list is made if it is missing. With `null` it takes the place of a plain value or an object. With an element it does not: that element was seen in a list, and if
     * something else has come in the list's place, this throws [ElementGoneException].
     *
     * If the block throws in the end, forget the id. The next edit can give the same one to another element.
     *
     * @throws ElementGoneException as [set] does, or if a plain value or an object stands where [after] was.
     * @throws ListSpotFullException if there is no room left right after [after]. That takes hundreds of elements, each put right beside the last one.
     * @throws IllegalArgumentException as [set] does.
     */
    public fun insert(path: JsonPath, after: ElementId?, content: JsonContent): ElementId =
        ElementId(open().insert(path.steps, after?.position, content))

    /**
     * Take away what is at [path], and all that is under it. Where nothing is, nothing changes, also if [path] leads through an
     * element that is gone, or that an object hides.
     *
     * The object or list around it stays, also if nothing is left in it. There is one exception: somebody took that object or
     * list away without having seen this part of it, so the part was all that still held it.
     *
     * @throws IllegalArgumentException if [path] is longer than [JsonCrdt.MAX_DEPTH], and for a key or an id as [set] does.
     */
    public fun remove(path: JsonPath) {
        open().remove(path.steps)
    }

    /** Runs [block], and gives all that it wrote as one change. */
    internal fun run(block: JsonEditor.() -> Unit): Patch<JsonCrdt> {
        try {
            block()
        } finally {
            ended = true
        }
        return Patch(JsonCrdt(edit.change().delta))
    }

    private fun open(): DocumentEdit {
        check(!ended) { "this edit has ended, and its change has left: use the editor only in the block of its own edit" }
        return edit
    }

    private inline fun <T> read(what: JsonCrdt.() -> T): T = JsonCrdt(open().now).what()
}
