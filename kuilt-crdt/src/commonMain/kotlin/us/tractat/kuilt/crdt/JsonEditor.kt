package us.tractat.kuilt.crdt

/**
 * What the block of a [JsonCrdt.edit] writes with. What it reads is the document as it is by then, with all that the block has
 * written so far.
 *
 * A write that throws changes nothing. If the block catches that, what it wrote before stays, and it can go on.
 *
 * It ends with the block. A use after that throws an [IllegalStateException], because the change has left by then.
 */
public class JsonEditor internal constructor(private val replica: ReplicaId, private var document: JsonCrdt) {
    private var change = JsonCrdt.empty()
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
     * @throws ElementGoneException if [path] leads to or through an element that is not there.
     * @throws IllegalArgumentException if [content] would be deeper than [JsonCrdt.MAX_DEPTH], or a text has half a surrogate pair in it.
     */
    public fun set(path: JsonPath, content: JsonContent) {
        write { set(replica, path.steps, content) }
    }

    /**
     * Add an element with [content] to the list at [path], right after the element [after], and return its id. With `null`
     * it goes to the front, and with the last of [elements] to the end:
     *
     * ```
     * insert(path, after = elements(path).lastOrNull(), content)
     * ```
     *
     * If [after] is gone by now, the new element goes where that one stood. The list is made if it is missing, and takes the
     * place of a plain value or an object.
     *
     * @throws ElementGoneException if [path] leads to or through an element that is not there.
     * @throws ListSpotFullException if there is no room left right after [after]. That takes hundreds of elements, each put right beside the last one.
     * @throws IllegalArgumentException as [set] does.
     */
    public fun insert(path: JsonPath, after: ElementId?, content: JsonContent): ElementId =
        write { insert(replica, path.steps, after?.position, content) }.elements(path).single()

    /**
     * Take away what is at [path], and all that is under it. Where nothing is, nothing changes, also if [path] leads through an
     * element that is gone.
     *
     * The object or list around it stays, also if nothing is left in it. There is one exception: somebody took that object or
     * list away without having seen this part of it, so the part was all that still held it.
     *
     * @throws IllegalArgumentException if [path] is longer than [JsonCrdt.MAX_DEPTH].
     */
    public fun remove(path: JsonPath) {
        write { remove(replica, path.steps) }
    }

    /** Runs [block], and gives all that it wrote as one change. */
    internal fun run(block: JsonEditor.() -> Unit): Patch<JsonCrdt> {
        try {
            block()
        } finally {
            ended = true
        }
        return Patch(change)
    }

    private inline fun <T> read(what: JsonCrdt.() -> T): T {
        check(!ended) { "this edit has ended, and its change has left: use the editor only in the block of its own edit" }
        return document.what()
    }

    /** Makes one more write on what is there by now, and gives what it changed. */
    private inline fun write(what: Document.() -> Patch<Document>): JsonCrdt {
        val written = JsonCrdt(read { document.what() }.delta)
        document = document.piece(written)
        change = change.piece(written)
        return written
    }
}
