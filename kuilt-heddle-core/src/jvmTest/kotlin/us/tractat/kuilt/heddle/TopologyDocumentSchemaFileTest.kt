package us.tractat.kuilt.heddle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps the checked-in schema and [TopologyDocument.JSON_SCHEMA] identical.
 *
 * `kuilt-heddle-core/schema/topology-document.schema.json` is what a host's `$ref` reads, at a
 * release's tag; the property is what a running host reads, and what `TopologyDocumentSchemaTest`
 * checks against the model on every target. If they could differ, the file could drift from the
 * model with every test still green. The file is declared an input of `jvmTest` in this module's
 * build script, so editing only the JSON re-runs this test rather than serving a cached pass.
 */
class TopologyDocumentSchemaFileTest {
    @Test
    fun checkedInSchemaEqualsTheEmbeddedCopy() {
        // Gradle runs JVM tests with the module directory as the working directory.
        val file = File("schema/topology-document.schema.json")
        assertTrue(file.isFile, "schema not found at ${file.absolutePath}")
        assertEquals(file.readText(), TopologyDocument.JSON_SCHEMA)
    }
}
