package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Not written yet. The tests come first (#3126). */
internal object DocumentSerializer : KSerializer<Document> {
    override val descriptor: SerialDescriptor = SerialDescriptor("us.tractat.kuilt.crdt.Document", Int.serializer().descriptor)
    override fun serialize(encoder: Encoder, value: Document): Unit = throw NotImplementedError()
    override fun deserialize(decoder: Decoder): Document = throw NotImplementedError()
}

internal class PackedDocument(val authors: List<ReplicaId>, val numbers: LongArray, val texts: List<String>)
internal class PackedDocumentWriter(@Suppress("unused") document: Document) { val packed: PackedDocument get() = throw NotImplementedError() }
internal class PackedDocumentReader(@Suppress("unused") packed: PackedDocument) { val document: Document get() = throw NotImplementedError() }
internal const val MAX_DEPTH: Int = 100
internal const val MAX_HOPS: Int = 512
internal class ListSpotFullException : IllegalStateException()
