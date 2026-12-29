package us.tractat.kuilt.wiredump

import java.io.File
import kotlin.system.exitProcess

/** The committed dump of one [module], in [file], against the types in its classes. */
internal class ModuleDump(private val module: String, private val file: File, serializers: ModuleSerializers) {
    private val committed: List<WireType> = if (file.exists()) WireText.read(file.readText()) else emptyList()

    /** The types as they are, each with the mark and the notes that the committed file gives it. */
    private val now: List<WireType> = run {
        val byName = committed.associateBy { it.name }
        val descriptors = Descriptors(serializers::isNamed)
        serializers.types().map { (name, descriptor) ->
            WireType(name, byName[name]?.mark ?: Mark.Unmarked, descriptors.shapeOf(descriptor), byName[name]?.notes.orEmpty())
        }
    }

    private val text: String = WireText.write(module, now)

    /** What differs from the committed file, empty when nothing does. */
    fun differences(): List<String> = when {
        now.isEmpty() -> listOfNotNull("$file is there, and :$module has no serializers".takeIf { file.exists() })
        !file.exists() -> listOf("$file is not there, and :$module has ${now.size} serialized types")
        file.readText() == text -> emptyList()
        else -> changedLines().ifEmpty { listOf("the comments or the order of the file") }
    }

    fun update(): List<String> = differences().also { changes ->
        when {
            changes.isEmpty() -> Unit
            now.isEmpty() -> file.delete()
            else -> {
                file.parentFile.mkdirs()
                file.writeText(text)
            }
        }
    }

    private fun changedLines(): List<String> {
        val before = committed.associateBy { it.name }
        val after = now.associateBy { it.name }
        return (before.keys + after.keys).sorted().filter { before[it] != after[it] }.flatMap { name ->
            val old = linesOf(before[name])
            val new = linesOf(after[name])
            listOf(name) + (old - new.toSet()).map { "  - $it" } + (new - old.toSet()).map { "  + $it" }
        }
    }

    private fun linesOf(type: WireType?): List<String> =
        type?.let { WireText.write(module, listOf(it)).lines().filterNot { line -> line.isBlank() || line.startsWith("//") } }.orEmpty()
}

/** Every committed dump and golden vector under [root], and the same at the [floor] tag once there is one. */
internal class Repository(private val root: File, private val floor: String) {

    /** False while nobody has tagged the floor, or this checkout did not fetch the tag. */
    val hasFloor: Boolean by lazy { git("tag", "--list", floor).isNotBlank() }

    fun problems(): List<String> {
        val modules = root.listFiles().orEmpty().filter { it.resolve("src").isDirectory }.sorted()
        val now = modules.map { it.resolve("api/wire/${it.name}.wire") }.filter { it.exists() }
            .flatMap { WireText.read(it.readText()) }
        check(now.isNotEmpty()) { "no wire formats under $root" }
        return WireRules.wrongMarks(now) + if (hasFloor) sinceTheFloor(now, modules) else emptyList()
    }

    private fun sinceTheFloor(now: List<WireType>, modules: List<File>): List<String> {
        val paths = git("ls-tree", "-r", "--name-only", floor).lines()
        val dumps = paths.filter { it.endsWith(".wire") && "/api/wire/" in it }
            .associate { it.substringBefore('/') to WireText.read(git("show", "$floor:$it")) }
        check(dumps.isNotEmpty()) { "$floor has no wire formats to compare with" }
        val outside = dumps.filterValues { types -> types.all { it.mark == Mark.Outside } }.keys
        val kept = modules.flatMap { it.walkTopDown().filter { file -> GoldenVectors.isIn(file.relativeTo(root).invariantSeparatorsPath) } }
            .flatMap { GoldenVectors.of(it.name, it.readText()) }.toSet()
        val edited = paths.filter { GoldenVectors.isIn(it) && it.substringBefore('/') !in outside }.flatMap { path ->
            (GoldenVectors.of(path, git("show", "$floor:$path")) - kept).map { "$path had a vector at $floor that is gone: ${it.take(60)}" }
        }
        return WireRules.breaks(dumps.values.flatten(), now) + edited
    }

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder("git", *arguments).directory(root).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed" }
        return output
    }
}

/**
 * `check` or `update`, the module, its dump and its class folders; or `verify`, the root folder and the floor's tag.
 * Gradle runs it. See `updateWireFormats` in `kuilt.kmp-library`.
 */
fun main(arguments: Array<String>) {
    val command = arguments[0]
    if (command == "verify") {
        val repository = Repository(File(arguments[1]), floor = arguments[2])
        fail(repository.problems(), "The wire formats break a rule. See \"The floor covers Quilter and Raft too\" in docs/architecture/session.md.")
        if (!repository.hasFloor) println("${arguments[2]} is not in this checkout, so nothing was compared with the floor.")
        return
    }
    val module = arguments[1]
    val classes = arguments[3].split(File.pathSeparator).map(::File)
    val dump = ModuleDump(module, File(arguments[2]), ModuleSerializers(classes, Thread.currentThread().contextClassLoader))
    when (command) {
        "update" -> dump.update().forEach(::println)
        "check" -> fail(
            dump.differences(),
            ":$module does not write what its dump says. If an older member can live with that, run ./gradlew :$module:updateWireFormats",
        )
        else -> error("no such command: $command")
    }
}

private fun fail(problems: List<String>, headline: String) {
    if (problems.isEmpty()) return
    System.err.println(headline)
    problems.forEach { System.err.println("  $it") }
    exitProcess(1)
}
