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
 * - [JsonEditor.set] replaces all at a place that had reached its author, and [JsonEditor.remove] takes that away. What another
 *   person writes there meanwhile stays, and only that. So if Ann removes a venue while Bob changes its price, the venue comes back with a
 *   price and no name.
 * - Two people who write a value at one place at once leave both, as [JsonContent.Value.candidates]. The next write settles it.
 * - An element of a list never changes places. If two people add at one spot at once, what each adds in one go stays together.
 * - If people make different kinds of thing at one place at once, a reader sees the object, or else the list. The rest is
 *   kept, but hidden. It shows if somebody who had not received it removes the object.
 * - There is no move. An app removes the element and inserts it again. If two people do that with one element at once, it is there
 *   twice. What somebody changes meanwhile in the old one comes back beside it, alone: a tick, and no text.
 *
 * **Every [edit] returns the change alone**: what was written and the way to it, and nothing that stands beside it. That is what
 * other devices need. With a `Quilter`, write `quilter.mutate { it.edit(replica) { set(path, content) } }`. Without one,
 * `doc.piece { it.edit(replica) { … } }` gives the document with the change in it. An edit says who makes it, and [ReplicaId] says
 * when an id can be used again.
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
     * Write to the document, and return the change. This is the only way to write one.
     *
     * [block] can write as often as it likes. Each write is made on what the ones before it left, reads in the block see that too,
     * and all of them travel as one change:
     *
     * ```
     * quilter.mutate { doc ->
     *     doc.edit(replica) {
     *         set(cafe / "name", JsonContent.Value("Café Rosa"))
     *         set(cafe / "price", JsonContent.Value(20))
     *     }
     * }
     * ```
     *
     * If [block] throws, there is no change at all, and the ids that its inserts returned mean nothing any more: the next edit can
     * give the same id to another element. If it writes nothing, the change is empty. `quilter.mutate` still sends that, as a
     * small frame, so where it happens often take `quilter.mutateOrSkip`, and give it `null` when there is nothing to write.
     *
     * **Make each edit on the document that has the last one in it.** Two edits that one [replica] makes on the same document
     * count alike, so each deletes what the other wrote, and no error says so. `quilter.mutate` and `doc.piece { it.edit(…) { … } }`
     * take the newest document.
     *
     * **So make no other edit of this document inside [block].** It would start without what the block has written so far, and both
     * would be lost. A `quilter.mutate` in the block of another throws an [IllegalStateException] for that reason. Give a helper that
     * writes the [JsonEditor], and let it write with that.
     *
     * **One edit is one message.** If it is larger than the connection allows (`Seam.maxPayloadBytes`), it does not arrive, and the others
     * get neither this edit nor what this device writes after it. A `Quilter` logs a warning then. So write a very large document in
     * several edits.
     *
     * A block with very many writes gets slow: each insert looks through its whole list, and each write copies the top level. On a JVM,
     * 1,000 inserts into one list took 0.08 s and 5,000 took 2 s, and 4,000 new top-level keys took 0.14 s. For that long
     * `quilter.mutate` lets nobody else write, and nothing that others send comes in.
     *
     * @param replica who writes.
     * @param block runs once, and before this returns. Its [JsonEditor] cannot be used afterwards.
     * @sample us.tractat.kuilt.crdt.sampleJsonCrdt
     */
    public fun edit(replica: ReplicaId, block: JsonEditor.() -> Unit): Patch<JsonCrdt> = JsonEditor(replica, document).run(block)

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
 * arrives. Tell the user, or let it go. A [JsonEditor.remove] of such an element does nothing and does not throw.
 */
public class ElementGoneException internal constructor(id: ElementId) :
    IllegalStateException("the element $id is not there: somebody removed it, something else has taken the list's place, or it is of another list")
