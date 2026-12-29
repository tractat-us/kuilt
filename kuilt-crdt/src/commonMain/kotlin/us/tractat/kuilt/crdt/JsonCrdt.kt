package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A shared JSON document: objects, lists and plain values, at any depth up to [MAX_DEPTH].
 *
 * Some friends plan a dinner in one. Ann changes the price of a venue while Bob adds another, each on their own phone
 * and with no signal. When the phones meet, both changes are there, on both.
 *
 * **What somebody wrote is there if it reached you, unless a change by somebody whom it had reached also reached you, and
 * that change replaced or removed it.** All else follows from that:
 *
 * - [set] replaces all at a place that had reached its author, and [remove] takes that away. What another person writes there
 *   meanwhile stays, and only that. So if Ann removes a venue while Bob changes its price, the venue comes back with a
 *   price and no name.
 * - Two people who write a value at one place at once leave both, as [JsonContent.Value.candidates]. The next write settles it.
 * - An element of a list never changes places. If two people add at one spot at once, what each adds in one go stays together.
 * - If people make different kinds of thing at one place at once, a reader sees the object, or else the list. The rest is
 *   kept, but hidden. It shows if somebody who had not received it removes the object.
 * - There is no move. An app removes the element and inserts it again. If two people do that with one element at once, it is there
 *   twice. What somebody changes meanwhile in the old one comes back beside it, alone: a tick, and no text.
 *
 * **Every write returns the change alone**: what was written and the way to it, and nothing that stands beside it. That is what
 * other devices need. With a `Quilter`, write `quilter.mutate { it.set(replica, path, content) }`. Without one,
 * `doc.piece { it.set(…) }` gives the document with the change in it. A write says who makes it, and [ReplicaId] says when an
 * id can be used again.
 *
 * What is removed leaves no entry behind, so there is nothing to clean up. Two small things do stay: a number for each
 * [ReplicaId] that ever wrote, which with a new id at each start is about 40 bytes for each start; and in the ids of the
 * elements that stood beside a removed one, for as long as they are there, a part of its id.
 *
 * `docs/architecture/json-document.md` has the reasons, what it costs, and how its format can grow.
 *
 * @sample us.tractat.kuilt.crdt.sampleJsonCrdt
 */
@Serializable(with = JsonCrdtSerializer::class)
public class JsonCrdt internal constructor(internal val document: Document) : Quilted<JsonCrdt> {

    /** The top-level keys, sorted. */
    public val keys: Set<String> get() = document.keys.sorted().toSet()

    /** The whole document, as one picture. The fields of each object are sorted by their key. */
    public val content: JsonContent.Object get() = JsonContent.Object(keys.associateWith { checkNotNull(this[it]) })

    /** What stands at the top-level [key], or `null` if nothing does. */
    public operator fun get(key: String): JsonContent? = document[key]?.read()

    /** What stands at [path], or `null` if nothing does. */
    public operator fun get(path: JsonPath): JsonContent? = document.read(path.steps)

    /**
     * The elements of the list at [path], first to last, in step with [JsonContent.List.elements]. It is empty if no list is
     * seen there.
     */
    public fun elements(path: JsonPath): List<ElementId> = document.elements(path.steps).map(::ElementId)

    /**
     * Put [content] at [path], in place of all that is there, and return the change.
     *
     * Objects on the way are made if they are missing, and take the place of a plain value or a list. An element that is written stays
     * where it is.
     *
     * **An app has to expect [ElementGoneException].** Somebody else can remove an element after the user saw it and before
     * their tap arrives here.
     *
     * @throws ElementGoneException if [path] leads to or through an element that is not there, or that nobody sees because an
     *   object has taken the place of its list.
     * @throws IllegalArgumentException if [content] would be deeper than [MAX_DEPTH], a text or key has half a surrogate pair in it,
     *   or the id of [replica] is empty or longer than 256 bytes.
     */
    public fun set(replica: ReplicaId, path: JsonPath, content: JsonContent): Patch<JsonCrdt> =
        change { set(replica, path.steps, content) }

    /**
     * Add an element with [content] to the list at [path], right after the element [after], and return the change. With `null`
     * it goes to the front, and with the last of [elements] to the end:
     *
     * ```
     * doc.insert(replica, path, doc.elements(path).lastOrNull(), content)
     * ```
     *
     * If [after] is gone by now, the new element goes where that one stood. The list is made if it is missing. With `null` it
     * takes the place of a plain value or an object. With an element it does not: that element was seen in a list, and if
     * something else has come in the list's place, this throws [ElementGoneException].
     *
     * The change holds the new element and no other, so its id is `patch.delta.elements(path).single()`.
     *
     * @throws ElementGoneException as [set] does, or if a plain value or an object stands where [after] was.
     * @throws ListSpotFullException if there is no room left right after [after]. That takes hundreds of elements, each put right beside the last one.
     * @throws IllegalArgumentException as [set] does.
     */
    public fun insert(replica: ReplicaId, path: JsonPath, after: ElementId?, content: JsonContent): Patch<JsonCrdt> =
        change { insert(replica, path.steps, after?.position, content) }

    /**
     * Take away what is at [path], and all that is under it, and return the change. Where nothing is, nothing changes, also if
     * [path] leads through an element that is gone, or that an object hides.
     *
     * The object or list around it stays, also if nothing is left in it. There is one exception: somebody took that object or
     * list away without having seen this part of it, so the part was all that still held it.
     *
     * @throws IllegalArgumentException if [path] is longer than [MAX_DEPTH], and for a key or an id as [set] does.
     */
    public fun remove(replica: ReplicaId, path: JsonPath): Patch<JsonCrdt> =
        change { remove(replica, path.steps) }

    private inline fun change(write: Document.() -> Patch<Document>): Patch<JsonCrdt> = Patch(JsonCrdt(document.write().delta))

    override fun piece(other: JsonCrdt): JsonCrdt = JsonCrdt(document.piece(other.document))

    override fun equals(other: Any?): Boolean = other is JsonCrdt && document == other.document
    override fun hashCode(): Int = document.hashCode()
    override fun toString(): String = "JsonCrdt($document)"

    public companion object {
        /**
         * How deep a document can be. The depth of a place is the number of keys and elements on the path to it, the
         * top-level key included.
         *
         * It is part of the format, so whoever can write a document can be sure that all others can read and merge it.
         */
        public const val MAX_DEPTH: Int = 100

        private val EMPTY = JsonCrdt(CausalMap.empty())

        /** The empty document. */
        public fun empty(): JsonCrdt = EMPTY
    }
}

/** [DocumentSerializer] for the document in a [JsonCrdt]. A field of a serializable class can so be a [JsonCrdt] too. */
internal object JsonCrdtSerializer : KSerializer<JsonCrdt> {
    override val descriptor: SerialDescriptor = SerialDescriptor("us.tractat.kuilt.crdt.JsonCrdt", DocumentSerializer.descriptor)
    override fun serialize(encoder: Encoder, value: JsonCrdt): Unit = DocumentSerializer.serialize(encoder, value.document)
    override fun deserialize(decoder: Decoder): JsonCrdt = JsonCrdt(DocumentSerializer.deserialize(decoder))
}

/**
 * A write named an element of a list that is not there, because somebody removed it or wrote something else in place of the list.
 * Nothing was changed.
 *
 * It can happen in an app without a fault: another person does that after the user saw the element, and before their tap
 * arrives. Tell the user, or let it go. A [JsonCrdt.remove] of such an element does nothing and does not throw.
 */
public class ElementGoneException internal constructor(id: ElementId) :
    IllegalStateException("the element $id is not there: somebody removed it, something else has taken the list's place, or it is of another list")
