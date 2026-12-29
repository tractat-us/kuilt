package us.tractat.kuilt.wiredump

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The comparison with the floor's tag, on a small repository of its own. */
class RepositoryTest {
    private val root: File = createTempDirectory("repository").toFile()
    private val repository get() = Repository(root, "v0.8.0")

    init {
        git("init", "--quiet")
        dump("kuilt-a", "growing k.A", "seq: Long")
        vectors("kuilt-a", "WireGoldenVectorTest", "\"bf63666d74016262\" +\n    \"631908406268630764\"")
        vectors("kuilt-a", "MergeVectorBytes", "\"LWWMap reads\" to \"{k=v}\"")
    }

    @Test
    fun beforeTheFloorIsTaggedOnlyTheMarksAreChecked() {
        assertFalse(repository.hasFloor)
        dump("kuilt-a", "fixed k.A", "seq: Int")
        assertEquals(emptyList(), repository.problems())
        dump("kuilt-a", "unmarked k.A", "seq: Int")
        assertEquals(1, repository.problems().size)
    }

    @Test
    fun fromTheTagOnAChangeIsCompared() {
        tagTheFloor()
        assertTrue(repository.hasFloor)
        assertEquals(emptyList(), repository.problems())
        dump("kuilt-a", "growing k.A", "seq: Long", "note: String (optional)")
        assertEquals(emptyList(), repository.problems())
        dump("kuilt-a", "growing k.A", "seq: Long", "note: String")
        assertEquals(listOf("k.A has a new field, note, that is not optional. An older member never sends it."), repository.problems())
    }

    @Test
    fun aVectorOfTheFloorMayMoveAndGetCompanyAndIsNeverEdited() {
        tagTheFloor()
        vectors("kuilt-a", "WireGoldenVectorTest", "\"bf63666d740162626319\" + \"08406268630764\", \"00112233445566778899\"")
        assertEquals(emptyList(), repository.problems())
        vectors("kuilt-a", "WireGoldenVectorTest", "\"bf63666d740162626319\" + \"08406268630765\"")
        vectors("kuilt-a", "MergeVectorBytes", "\"LWWMap reads\" to \"{k=w}\"")
        assertEquals(2, repository.problems().size)
    }

    @Test
    fun aModuleOutsideTheFloorMayEditItsVectors() {
        dump("kuilt-b", "outside k.B", "seq: Long")
        vectors("kuilt-b", "DealWireGoldenVectorTest", "\"bf63666d74016262631908406268630764\"")
        tagTheFloor()
        vectors("kuilt-b", "DealWireGoldenVectorTest", "\"00112233445566778899\"")
        assertEquals(emptyList(), repository.problems())
    }

    /** A tag on the wrong commit must not pass for a floor that nothing breaks. */
    @Test
    fun aFloorWithoutDumpsIsAnError() {
        git("rm", "--quiet", "--cached", "-r", "--ignore-unmatch", ".")
        commitAndTag()
        assertFailsWith<IllegalStateException> { repository.problems() }
    }

    private fun tagTheFloor() {
        git("add", ".")
        commitAndTag()
    }

    private fun commitAndTag() {
        git("commit", "--quiet", "--allow-empty", "--no-gpg-sign", "-m", "the floor")
        git("tag", "--no-sign", "v0.8.0")
    }

    private fun dump(module: String, head: String, vararg fields: String) = write(
        "$module/api/wire/$module.wire",
        "// The head of the file.\n\n$head = fields\n" + fields.joinToString("") { "  $it\n" },
    )

    private fun vectors(module: String, name: String, text: String) = write("$module/src/commonTest/kotlin/$name.kt", text)

    private fun write(path: String, text: String) = root.resolve(path).run {
        parentFile.mkdirs()
        writeText(text)
    }

    private fun git(vararg arguments: String) {
        val identity = arrayOf("-c", "user.name=rig", "-c", "user.email=rig@example.invalid", "-c", "core.hooksPath=/dev/null")
        val process = ProcessBuilder("git", *identity, *arguments).directory(root).inheritIO().start()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}" }
    }
}
