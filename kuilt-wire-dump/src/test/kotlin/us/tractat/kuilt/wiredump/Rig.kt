package us.tractat.kuilt.wiredump

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.reflect.KClass

/** Dumps [types] alone, as if they were a module of their own. */
internal fun serializersOf(vararg types: KClass<*>): ModuleSerializers {
    val folder = createTempDirectory("wire").toFile()
    types.forEach { type ->
        val name = type.java.name.replace('.', '/')
        val source = File(type.java.protectionDomain.codeSource.location.toURI()).resolve("$name.class")
        source.copyTo(folder.resolve("$name.class"))
    }
    return ModuleSerializers(listOf(folder), type().java.classLoader)
}

private fun type() = ModuleSerializers::class

/** The one type of [type]'s module, as the entry `T`, so that two of them can stand for one type before and after. */
internal fun wireType(type: KClass<*>, mark: Mark): WireType {
    val serializers = serializersOf(type)
    return WireType("T", mark, Descriptors(serializers::isNamed).shapeOf(serializers.types().values.single()))
}
