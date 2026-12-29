package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.LongArraySerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure

/**
 * Writes a [Document], or a change to one, in its own packed form. `docs/architecture/json-document.md`
 * says what may be added to it later, and how.
 *
 * Four fields, in this order: the format number `f`, the authors `by`, the numbers `n` and the texts `s`. Everything
 * but names and texts is in `n`, which [PackedDocumentWriter] lays out. The fields never nest, however deep the document.
 *
 * Equal documents have equal bytes. What no document can hold is refused with an [IllegalArgumentException] while it is read.
 */
@OptIn(ExperimentalSerializationApi::class)
internal object DocumentSerializer : KSerializer<Document> {
    private const val FORMAT = 1

    private const val FORMAT_FIELD = 0
    private const val AUTHORS_FIELD = 1
    private const val NUMBERS_FIELD = 2
    private const val TEXTS_FIELD = 3
    private const val OLD_FIELD = 4

    private val authorsSerializer = ListSerializer(ReplicaId.serializer())
    private val numbersSerializer = LongArraySerializer()
    private val textsSerializer = ListSerializer(String.serializer())

    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("us.tractat.kuilt.crdt.Document") {
        element("f", Int.serializer().descriptor)
        element("by", authorsSerializer.descriptor)
        element("n", numbersSerializer.descriptor)
        element("s", textsSerializer.descriptor)
        // The one field of a `JsonCrdt` as it was before. It is never written, and known only to be refused by name.
        element("causal", Boolean.serializer().descriptor, isOptional = true)
    }

    override fun serialize(encoder: Encoder, value: Document) {
        val packed = PackedDocumentWriter(value).packed
        encoder.encodeStructure(descriptor) {
            encodeIntElement(descriptor, FORMAT_FIELD, FORMAT)
            encodeSerializableElement(descriptor, AUTHORS_FIELD, authorsSerializer, packed.authors)
            encodeSerializableElement(descriptor, NUMBERS_FIELD, numbersSerializer, packed.numbers)
            encodeSerializableElement(descriptor, TEXTS_FIELD, textsSerializer, packed.texts)
        }
    }

    override fun deserialize(decoder: Decoder): Document = decoder.decodeStructure(descriptor) {
        var authors: List<ReplicaId>? = null
        var numbers: LongArray? = null
        var texts: List<String>? = null
        var known = false
        while (true) {
            val field = decodeElementIndex(descriptor)
            if (field == CompositeDecoder.DECODE_DONE) break
            if (field == OLD_FIELD) throw SerializationException(OLD_FORMAT)
            // A newer format may give the other fields another shape. So its number is checked before they are read.
            if (field == FORMAT_FIELD) checkFormat(decodeIntElement(descriptor, field)).also { known = true }
            else if (!known) throw SerializationException(NO_FORMAT)
            else when (field) {
                AUTHORS_FIELD -> authors = decodeSerializableElement(descriptor, field, authorsSerializer)
                NUMBERS_FIELD -> numbers = decodeSerializableElement(descriptor, field, numbersSerializer)
                TEXTS_FIELD -> texts = decodeSerializableElement(descriptor, field, textsSerializer)
                else -> throw SerializationException("a document has no field $field")
            }
        }
        if (!known) throw SerializationException(NO_FORMAT)
        fun missing(name: String): Nothing = throw SerializationException("a document without its field '$name'")
        PackedDocumentReader(PackedDocument(authors ?: missing("by"), numbers ?: missing("n"), texts ?: missing("s"))).document
    }

    private fun checkFormat(format: Int) {
        if (format > FORMAT) throw SerializationException("a document in format $format, from a newer kuilt. This one reads up to $FORMAT")
        if (format < FORMAT) throw SerializationException("a document in format $format, which never existed")
    }

    private const val NO_FORMAT = "not a document: it does not start with a format number"
    private const val OLD_FORMAT = "a JsonCrdt in the format before documents had one history (#3126). " +
        "It cannot be read or converted. Write it out as JSON with the build that wrote it"
}

/** What is written of a document: each author once, each text once, and all else as numbers. */
internal class PackedDocument(val authors: List<ReplicaId>, val numbers: LongArray, val texts: List<String>)
