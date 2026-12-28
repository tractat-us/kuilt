@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.cluster

import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule

/**
 * Every field that [value] never writes, as `serialName.field`, sorted.
 *
 * A golden vector alone cannot see a new field with a default: these codecs omit a field at its
 * default, so the bytes do not move. Asserting that a vector's value leaves nothing out turns that
 * change red too. A type that appears several times needs each field written by one of them.
 * Each module with wire vectors has its own copy, since a shared one would be published API.
 */
internal fun <T> fieldsLeftOut(serializer: SerializationStrategy<T>, value: T): List<String> =
    FieldRecorder().also { it.encodeSerializableValue(serializer, value) }.leftOut()

private class FieldRecorder : AbstractEncoder() {
    private val declared = mutableSetOf<String>()
    private val written = mutableSetOf<String>()

    fun leftOut(): List<String> = (declared - written).sorted()

    override val serializersModule: SerializersModule = EmptySerializersModule()

    override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int): Boolean = false

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        if (descriptor.kind == StructureKind.CLASS) declared += descriptor.elementNames.map { "${descriptor.serialName}.$it" }
        return this
    }

    override fun encodeElement(descriptor: SerialDescriptor, index: Int): Boolean {
        if (descriptor.kind == StructureKind.CLASS) written += "${descriptor.serialName}.${descriptor.getElementName(index)}"
        return true
    }

    override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) = Unit

    override fun encodeNull() = Unit

    override fun encodeValue(value: Any) = Unit
}
