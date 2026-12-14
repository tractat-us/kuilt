package us.tractat.kuilt.heddle

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule

/**
 * A 64-bit digest of [value] as [serializer] writes it: FNV-1a over an unambiguous byte stream of
 * every call the serializer makes. What a [LocalHeddleDelta] names its full copy by (#4162).
 *
 * It is stable across platforms and releases for as long as the serializer writes the same calls:
 * it reads no `hashCode`, whose value for an enum differs between runs on the JVM, and no map
 * order, since every map and set in a snapshot goes through a canonical serializer. It is the
 * serialized form that is digested, so two values that encode alike digest alike, and the
 * digest moves exactly when the encoding does.
 *
 * The stream is prefix-free, so two different call sequences never feed the same bytes: every
 * call writes a tag of its own first; a string writes its UTF-8 length before its bytes; a
 * structure writes its start, each element's name before the element, and its end; a collection
 * writes its size; an enum writes its constant's name, not its ordinal.
 *
 * It survives the changes a snapshot format allows, as the snapshot's own bytes do, so a later
 * release still matches a full copy stored by an earlier one. An element holding its default is
 * left out, as a default `Json` leaves it out, so a field added with a default leaves every digest
 * where it was. An element is named by its serial name, not its index, so a field added between
 * two others moves no index into the stream.
 */
internal fun <T> digestOf(serializer: SerializationStrategy<T>, value: T): Long =
    DigestEncoder().also { it.encodeSerializableValue(serializer, value) }.digest

/** The FNV-1a 64 state, and the encoder that feeds it. Not reusable: one value per instance. */
@OptIn(ExperimentalSerializationApi::class)
private class DigestEncoder : AbstractEncoder() {
    override val serializersModule: SerializersModule = EmptySerializersModule()

    var digest: Long = OFFSET_BASIS
        private set

    private fun byte(b: Int) {
        digest = (digest xor (b.toLong() and 0xFFL)) * PRIME
    }

    private fun long(v: Long) {
        for (shift in 56 downTo 0 step 8) byte((v ushr shift).toInt())
    }

    private fun tag(t: Char) = byte(t.code)

    private fun text(s: String) {
        val bytes = s.encodeToByteArray()
        long(bytes.size.toLong())
        for (b in bytes) byte(b.toInt())
    }

    override fun encodeElement(descriptor: SerialDescriptor, index: Int): Boolean {
        tag('i')
        text(descriptor.getElementName(index))
        return true
    }

    /** A default is left out, as a default `Json` leaves it out: see "It survives". */
    override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int): Boolean = false

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        tag('{')
        return this
    }

    override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder {
        tag('[')
        long(collectionSize.toLong())
        return this
    }

    override fun endStructure(descriptor: SerialDescriptor) = tag('}')

    override fun encodeNull() = tag('n')

    override fun encodeNotNullMark() = tag('m')

    override fun encodeBoolean(value: Boolean) {
        tag('z')
        byte(if (value) 1 else 0)
    }

    override fun encodeByte(value: Byte) {
        tag('b')
        byte(value.toInt())
    }

    override fun encodeShort(value: Short) {
        tag('h')
        long(value.toLong())
    }

    override fun encodeInt(value: Int) {
        tag('d')
        long(value.toLong())
    }

    override fun encodeLong(value: Long) {
        tag('l')
        long(value)
    }

    override fun encodeFloat(value: Float) {
        tag('f')
        long(value.toRawBits().toLong())
    }

    override fun encodeDouble(value: Double) {
        tag('g')
        long(value.toRawBits())
    }

    override fun encodeChar(value: Char) {
        tag('c')
        long(value.code.toLong())
    }

    override fun encodeString(value: String) {
        tag('s')
        text(value)
    }

    override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
        tag('e')
        text(enumDescriptor.getElementName(index))
    }

    override fun encodeInline(descriptor: SerialDescriptor): Encoder = this

    private companion object {
        const val OFFSET_BASIS: Long = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        const val PRIME: Long = 0x100000001b3L
    }
}
