@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.wiredump

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.descriptors.elementNames

/**
 * Turns a [SerialDescriptor] into a [Shape].
 *
 * A field whose type has an entry of its own is given by name: [isNamed] says which these are. Any other type is
 * written out where it is used, a generic one with its arguments. So no change can hide behind a name that is
 * listed nowhere.
 */
internal class Descriptors(private val isNamed: (serialName: String) -> Boolean) {

    fun shapeOf(descriptor: SerialDescriptor): Shape = shapeOf(descriptor, listOf(descriptor.plainName))

    private fun shapeOf(descriptor: SerialDescriptor, open: List<String>): Shape = when {
        descriptor.isInline -> Shape.Plain(typeText(descriptor.getElementDescriptor(0), open))
        else -> when (descriptor.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> Shape.Fields(fieldsOf(descriptor, open), notesOf(descriptor.annotations))
            SerialKind.ENUM -> Shape.Enumerated(descriptor.elementNames.toList(), notesOf(descriptor.annotations))
            PolymorphicKind.SEALED -> Shape.OneOf(kindsOf(descriptor, open), notesOf(descriptor.annotations))
            else -> Shape.Plain(spellOut(descriptor, open))
        }
    }

    private fun fieldsOf(descriptor: SerialDescriptor, open: List<String>): List<Field> =
        (0 until descriptor.elementsCount).map { index ->
            val notes = notesOf(descriptor.getElementAnnotations(index))
            Field(
                name = descriptor.getElementName(index),
                type = typeText(descriptor.getElementDescriptor(index), open) + if (notes.isEmpty()) "" else " $notes",
                optional = descriptor.isElementOptional(index),
            )
        }

    /** A sealed descriptor has two elements, the name on the wire and the value, and the value lists the kinds. */
    private fun kindsOf(descriptor: SerialDescriptor, open: List<String>): Map<String, Shape> {
        val kinds = descriptor.getElementDescriptor(1).elementDescriptors.sortedBy { it.serialName }
        return kinds.associate { it.serialName to shapeOf(it, open + it.serialName) }
    }

    private fun typeText(descriptor: SerialDescriptor, open: List<String>): String {
        val name = descriptor.plainName
        // Every list has one name and every map another, so one inside another is not the same type again.
        val collection = descriptor.kind == StructureKind.LIST || descriptor.kind == StructureKind.MAP
        val text = when {
            collection -> spellOut(descriptor, open)
            isNamed(name) || name in open -> name
            else -> spellOut(descriptor, open + name)
        }
        return if (descriptor.isNullable) "$text?" else text
    }

    private fun spellOut(descriptor: SerialDescriptor, open: List<String>): String {
        val name = descriptor.plainName
        val elements = descriptor.elementDescriptors.toList()
        return when (val kind = descriptor.kind) {
            is PrimitiveKind -> kind.toString().lowercase().replaceFirstChar { it.uppercase() }
            StructureKind.LIST -> if (elements.size == 1) "list<${typeText(elements[0], open)}>" else inBraces(descriptor, open)
            StructureKind.MAP -> "map<${typeText(elements[0], open)}, ${typeText(elements[1], open)}>"
            StructureKind.CLASS, StructureKind.OBJECT ->
                if (descriptor.isInline) typeText(elements[0], open) else inBraces(descriptor, open)
            SerialKind.ENUM -> "$name{${descriptor.elementNames.joinToString()}}"
            PolymorphicKind.SEALED -> name + kindsOf(descriptor, open).entries.joinToString(prefix = "{", postfix = "}") { (key, shape) ->
                "$key${(shape as? Shape.Fields)?.fields?.joinToString(prefix = "{", postfix = "}") ?: " = $shape"}"
            }
            SerialKind.CONTEXTUAL -> name
            PolymorphicKind.OPEN -> "any registered $name"
        }
    }

    private fun inBraces(descriptor: SerialDescriptor, open: List<String>): String =
        descriptor.plainName + fieldsOf(descriptor, open).joinToString(prefix = "{", postfix = "}") +
            notesOf(descriptor.annotations).let { if (it.isEmpty()) "" else " $it" }

    /** An annotation such as `@ByteString` or `@CborArray` changes the bytes, so it is part of the format. */
    private fun notesOf(annotations: List<Annotation>): String = annotations.joinToString(" ") { noteOf(it) }

    private fun noteOf(annotation: Annotation): String {
        val arguments = annotation.toString().substringAfter('(', "").removeSuffix(")")
        return "@" + annotation.annotationClass.java.simpleName + if (arguments.isEmpty()) "" else "($arguments)"
    }

    /** The descriptor of a nullable type has a `?` after its type's name. */
    private val SerialDescriptor.plainName: String get() = serialName.removeSuffix("?")
}
