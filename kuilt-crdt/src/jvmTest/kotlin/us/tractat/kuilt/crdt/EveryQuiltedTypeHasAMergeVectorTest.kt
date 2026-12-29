package us.tractat.kuilt.crdt

import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A new [Quilted] type is found in the compiled classes, so that nobody can forget its vector. */
class EveryQuiltedTypeHasAMergeVectorTest {

    @Test
    fun noTypeIsWithoutACase() {
        val root = File(Quilted::class.java.protectionDomain.codeSource.location.toURI())
        assertTrue(root.isDirectory, "$root is not a folder of classes")
        val types = root.walkTopDown().filter { it.extension == "class" }
            .map { Class.forName(it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.'), false, javaClass.classLoader) }
            .filter { Quilted::class.java.isAssignableFrom(it) && !it.isInterface && Modifier.isPublic(it.modifiers) }
            .map { if (JsonNode::class.java.isAssignableFrom(it)) JsonNode::class.java else it }
            .toSet()
        assertTrue(types.size > 20, "found only $types")
        val covered = mergeCases().map { it.name.substringBefore(' ') }.toSet()
        assertEquals(emptySet(), types.map { it.simpleName }.toSet() - covered, "add a case to mergeCases()")
    }
}
