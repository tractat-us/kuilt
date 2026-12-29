@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.wiredump

import java.io.File
import java.lang.reflect.Modifier
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.buildSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Finds every serializer in a module's compiled classes, private ones too.
 *
 * It takes each `@Serializable` type, and each hand-written `KSerializer` that no such type names. So a new format is
 * found without anybody listing it. One that cannot be made here, because it takes something other than serializers,
 * [fails the dump][serializerOf] and is not left out.
 *
 * What it does not see: a layout written byte by byte, such as a gossip frame's; a codec's settings; which list or map
 * of known types is sent as a whole; and code that the JVM does not compile. The golden vectors cover the first three.
 */
internal class ModuleSerializers(private val classes: List<File>, private val loader: ClassLoader) {

    fun types(): Map<String, SerialDescriptor> {
        val candidates = classFiles().map { Class.forName(it, false, loader) }.toList()
        val annotated = candidates.filter { it.isAnnotationPresent(Serializable::class.java) }
        val byType = annotated.filterNot(::isKindOfSealed).associateWith(::serializerOf)
        val named = (byType.values + annotated.filter(::isKindOfSealed).map(::serializerOf)).map { it.javaClass }.toSet()
        val byHand = candidates.filter { isHandWritten(it) && it !in named }.associateWith(::instantiate)
        return (byType + byHand).entries.associate { (type, serializer) -> dottedName(type) to serializer.descriptor }
    }

    /** Whether [serialName] is a type with an entry of its own, in this module or another. A generic one is written out. */
    fun isNamed(serialName: String): Boolean {
        var name = serialName
        while (true) {
            val type = runCatchingMissing { Class.forName(name, false, loader) }
            if (type != null) {
                return type.isAnnotationPresent(Serializable::class.java) && type.typeParameters.isEmpty() && !isKindOfSealed(type)
            }
            if ('.' !in name) return false
            name = name.substringBeforeLast('.') + "$" + name.substringAfterLast('.')
        }
    }

    /** The class files that mention kotlinx.serialization, so that nothing else of the module has to load. */
    private fun classFiles(): Sequence<String> = classes.asSequence().flatMap { root ->
        root.walkTopDown()
            .filter { it.extension == "class" && MENTION in it.readText(Charsets.ISO_8859_1) }
            .map { it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.') }
    }.filterNot { it.endsWith("module-info") }.sorted()

    /** A kind of a sealed `@Serializable` type is listed inside that type. */
    private fun isKindOfSealed(type: Class<*>): Boolean = (listOfNotNull(type.superclass) + type.interfaces).any { parent ->
        parent.isAnnotationPresent(Serializable::class.java) &&
            serializerOf(parent).descriptor.kind == PolymorphicKind.SEALED ||
            parent != Any::class.java && isKindOfSealed(parent)
    }

    private fun serializerOf(type: Class<*>): KSerializer<*> {
        val owners = type.declaredFields.filter { Modifier.isStatic(it.modifiers) }.mapNotNull { field ->
            field.isAccessible = true
            field.get(null)
        }
        owners.forEach { owner ->
            val method = owner.javaClass.declaredMethods.firstOrNull { method ->
                method.name == "serializer" && KSerializer::class.java.isAssignableFrom(method.returnType) &&
                    method.parameterCount == type.typeParameters.size
            }
            if (method != null) {
                method.isAccessible = true
                return method.invoke(owner, *placeholders(type)) as KSerializer<*>
            }
        }
        val generated = runCatchingMissing { Class.forName(type.name + "$\$serializer", false, loader) }
        return instantiate(generated ?: error("$type is @Serializable and has no serializer that can be found"))
    }

    private fun isHandWritten(type: Class<*>): Boolean =
        KSerializer::class.java.isAssignableFrom(type) && !Modifier.isAbstract(type.modifiers) &&
            !type.isInterface && !type.name.endsWith("$\$serializer")

    private fun instantiate(type: Class<*>): KSerializer<*> {
        type.declaredFields.firstOrNull { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) }?.let {
            it.isAccessible = true
            return it.get(null) as KSerializer<*>
        }
        val constructor = type.declaredConstructors.firstOrNull { made ->
            made.parameterTypes.all { it == KSerializer::class.java }
        } ?: error("$type takes more than serializers, so its format cannot be dumped. Give it a constructor that does not.")
        constructor.isAccessible = true
        val names = type.typeParameters.map { it.name }
        val arguments = List(constructor.parameterCount) { Placeholder(names.getOrElse(it) { index -> "T$index" }) }
        return constructor.newInstance(*arguments.toTypedArray()) as KSerializer<*>
    }

    private fun placeholders(type: Class<*>): Array<Any> = type.typeParameters.map { Placeholder(it.name) }.toTypedArray()

    private fun dottedName(type: Class<*>): String = type.name.replace('$', '.')

    /** Stands for the type argument [name] of a generic type. */
    @OptIn(InternalSerializationApi::class)
    private class Placeholder(name: String) : KSerializer<Any> {
        override val descriptor: SerialDescriptor = buildSerialDescriptor(name, SerialKind.CONTEXTUAL)

        override fun serialize(encoder: Encoder, value: Any) = error("only its descriptor is read")

        override fun deserialize(decoder: Decoder): Any = error("only its descriptor is read")
    }

    private companion object {
        const val MENTION = "kotlinx/serialization/"

        inline fun <T> runCatchingMissing(find: () -> T): T? = try {
            find()
        } catch (_: ClassNotFoundException) {
            null
        }
    }
}
