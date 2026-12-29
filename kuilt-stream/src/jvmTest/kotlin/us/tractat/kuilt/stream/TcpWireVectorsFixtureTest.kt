package us.tractat.kuilt.stream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// not wire vectors: they are in TcpWireV1Vectors.kt and TcpWireV1PacedVectors.kt

/**
 * Keeps the checked-in golden vectors and the copies the common tests run against identical.
 *
 * `kuilt-stream/wire/tcp-wire-v1.vectors.json` is what an implementer in another language reads;
 * [TCP_WIRE_V1_VECTORS] is what `TcpWireVectorsTest` checks kuilt against on every target. The paced
 * vectors are the same pair again. If they could differ, a file could drift from the code with every
 * test still green. The directory is declared an input of `jvmTest` in this module's build script, so editing only the JSON re-runs this test
 * rather than serving a cached pass.
 */
class TcpWireVectorsFixtureTest {
    @Test
    fun checkedInFixtureEqualsTheEmbeddedCopy() = assertCopied("tcp-wire-v1.vectors.json", TCP_WIRE_V1_VECTORS)

    @Test
    fun checkedInPacedFixtureEqualsTheEmbeddedCopy() =
        assertCopied("tcp-wire-v1-paced.vectors.json", TCP_WIRE_V1_PACED_VECTORS)

    private fun assertCopied(name: String, embedded: String) {
        // Gradle runs JVM tests with the module directory as the working directory.
        val file = File("wire/$name")
        assertTrue(file.isFile, "fixture not found at ${file.absolutePath}")
        assertEquals(file.readText(), embedded)
    }
}
