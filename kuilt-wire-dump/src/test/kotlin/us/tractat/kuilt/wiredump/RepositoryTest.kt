package us.tractat.kuilt.wiredump

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The comparison with the releases since the floor, on a small repository of its own. */
class RepositoryTest {
    private val root: File = createTempDirectory("repository").toFile()

    init {
        git("init", "--quiet")
        write("gradle.properties", "kuiltFloor=0.8.0\n")
        dump("kuilt-a", "growing k.A", "seq: Long")
        vectors("kuilt-a", "ChallengeTest", "// wire vectors: a challenge\nf(\"bf63\" +\n    \"7401\", 3)")
    }

    @Test
    fun beforeTheFloorIsReleasedOnlyTheMarksAreChecked() {
        release("v0.7.9", "")
        dump("kuilt-a", "fixed k.A", "seq: Int")
        assertEquals(emptyList(), problems())
        assertEquals(emptyList(), repository().compared)
        dump("kuilt-a", "unmarked k.A", "seq: Int")
        assertEquals(1, problems().size)
    }

    @Test
    fun fromTheFloorOnAChangeIsCompared() {
        release("v0.8.0")
        assertEquals(emptyList(), problems())
        dump("kuilt-a", "growing k.A", "seq: Long", "note: String (optional)")
        assertEquals(emptyList(), problems())
        dump("kuilt-a", "growing k.A", "seq: Long", "note: String")
        assertEquals(listOf("Since v0.8.0: k.A has a new field, note, that is not optional. An older member never sends it."), problems())
    }

    /** 0.8.1 reads what 0.8.0 never had. */
    @Test
    fun whatALaterReleaseAddedMayNotChangeEither() {
        release("v0.8.0")
        dump("kuilt-a", "growing k.A", "seq: Long", "note: String (optional)")
        dump("kuilt-new", "fixed k.New", "id: Long")
        vectors("kuilt-a", "NewTest", "// wire vectors: a note\nf(\"0a\")")
        release("v0.8.1")
        assertEquals(emptyList(), problems())
        dump("kuilt-a", "growing k.A", "seq: Long", "note: Int (optional)")
        dump("kuilt-new", "fixed k.New", "id: Int")
        vectors("kuilt-a", "NewTest", "// wire vectors: a note\nf(\"0b\")")
        assertEquals(List(3) { "Since v0.8.1" }, problems().map { it.substringBefore(':') })
    }

    @Test
    fun aBreakIsSaidOnceForTheOldestReleaseThatHasIt() {
        release("v0.8.0")
        release("v0.8.1")
        dump("kuilt-a", "growing k.A", "id: Long (optional)")
        assertEquals(listOf("Since v0.8.0: k.A has lost its field seq."), problems())
    }

    @Test
    fun aRegisteredVectorMayMoveAndGetCompanyAndIsNeverEdited() {
        release("v0.8.0")
        write("kuilt-a/src/commonTest/kotlin/ChallengeTest.kt", "")
        vectors("kuilt-a", "MovedTest", "// wire vectors: a challenge\nf(\"00\", \"bf637401\", 4, 3)")
        assertEquals(emptyList(), problems())
        vectors("kuilt-a", "MovedTest", "// wire vectors: a challenge\nf(\"bf637402\", 4)")
        assertEquals(2, problems().size, "the bytes and the number")
        vectors("kuilt-a", "MovedTest", "")
        assertEquals(listOf("Since v0.8.0: the wire vectors \"a challenge\" are gone. They were in kuilt-a/src/commonTest/kotlin/ChallengeTest.kt."), problems())
    }

    @Test
    fun aVectorThatNobodyRegisteredIsFound() {
        vectors("kuilt-a", "GrantTest", "f(\"bf63666d74016262631908406268630764\")")
        vectors("kuilt-a", "RootGoldenTest", "f(1469598103934665603L)")
        assertEquals(2, problems().size)
        vectors("kuilt-a", "GrantTest", "// wire vectors: a grant\nf(\"bf63666d74016262631908406268630764\")")
        vectors("kuilt-a", "RootGoldenTest", "// not wire vectors: made up\nf(1469598103934665603L)")
        assertEquals(emptyList(), problems())
    }

    /** It has no dump, since it writes its bytes by hand. Its first group makes it a module of the floor. */
    @Test
    fun aModuleWithoutADumpIsHeldToItsFirstGroup() {
        vectors("kuilt-hand", "OtherTest", "f(\"bf63666d74016262631908406268630764\")")
        assertEquals(emptyList(), problems())
        vectors("kuilt-hand", "HandTest", "// wire vectors: by hand\nf(\"01\")")
        assertEquals(1, problems().size)
    }

    @Test
    fun aModuleOutsideTheFloorNeedsNoLines() {
        dump("kuilt-b", "outside k.B", "seq: Long")
        vectors("kuilt-b", "DealWireGoldenVectorTest", "f(\"bf63666d74016262631908406268630764\")")
        assertEquals(emptyList(), problems())
    }

    @Test
    fun twoGroupsWithOneNameAreAnError() {
        vectors("kuilt-a", "GrantTest", "// wire vectors: a challenge\nf(\"01\")")
        assertEquals(1, problems().size)
    }

    /** Else a slip of the pen would turn the comparison off, and the build would stay green. */
    @Test
    fun aFloorWithoutATagIsAnErrorOnceAnotherReleaseHadOne() {
        release("v0.8.1")
        assertEquals(1, problems().size, "0.8.1 is there, and 0.8.0 is not")
        release("v0.8.0")
        assertEquals(emptyList(), problems())
        assertEquals(1, problems(Release(0, 9, 0)).size, "raised before 0.9.0 is released")
    }

    /** A tag on the wrong commit must not pass for a floor that nothing breaks. */
    @Test
    fun aFloorWithoutDumpsIsAnError() {
        git("commit", "--quiet", "--allow-empty", "--no-gpg-sign", "-m", "nothing")
        git("tag", "--no-sign", "v0.8.0")
        assertFailsWith<IllegalStateException> { problems() }
    }

    private fun repository(floor: Release = Release(0, 8, 0)) = Repository(root, floor)

    private fun problems(floor: Release = Release(0, 8, 0)): List<String> = repository(floor).problems()

    private fun release(tag: String, properties: String = "kuiltFloor=0.8.0\n") {
        write("gradle.properties", properties)
        git("add", ".")
        git("commit", "--quiet", "--allow-empty", "--no-gpg-sign", "-m", tag)
        git("tag", "--no-sign", tag)
    }

    private fun dump(module: String, head: String, vararg fields: String) = write(
        "$module/api/wire/$module.wire",
        "// The head of the file.\n\n$head = fields\n" + fields.joinToString("") { "  $it\n" },
    ).also { root.resolve("$module/src").mkdirs() }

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
