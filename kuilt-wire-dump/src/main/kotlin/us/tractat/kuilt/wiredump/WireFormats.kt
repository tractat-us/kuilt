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
        return (before.keys + after.keys).sorted().filter { before[it]?.shape != after[it]?.shape }
            .flatMap { name -> listOf(name) + changes(before[name]?.shape, after[name]?.shape).map { "  $it" } }
    }
}

/**
 * `check` or `update`, the module, its dump and its class folders; or `verify`, the root folder and the floor's tag.
 * Gradle runs it. See `updateWireFormats` in `kuilt.kmp-library`.
 */
fun main(arguments: Array<String>) {
    val command = arguments[0]
    if (command == "verify") {
        val floor = checkNotNull(Release.parse(arguments[2])) { "kuiltFloor is not a release: ${arguments[2]}" }
        val repository = Repository(File(arguments[1]), floor)
        fail(repository.problems(), "The wire formats break a rule. $WHERE_TO_READ")
        val tags = repository.compared.joinToString { it.tag }
        println(if (tags.isEmpty()) "${floor.tag} is not released yet, so nothing was compared with it." else "Compared with $tags.")
        return
    }
    val module = arguments[1]
    val classes = arguments[3].split(File.pathSeparator).map(::File)
    val dump = ModuleDump(module, File(arguments[2]), ModuleSerializers(classes, Thread.currentThread().contextClassLoader))
    when (command) {
        "update" -> dump.update().forEach(::println)
        "check" -> fail(
            dump.differences(),
            ":$module does not write what its dump says. $WHERE_TO_READ If an older member can live with the change, run ./gradlew :$module:updateWireFormats",
        )
        else -> error("no such command: $command")
    }
}

private const val WHERE_TO_READ =
    "\"The floor covers `Quilter` and Raft too\" in docs/architecture/session.md says which changes an older member can live with."

private fun fail(problems: List<String>, headline: String) {
    if (problems.isEmpty()) return
    System.err.println(headline)
    problems.forEach { System.err.println("  $it") }
    exitProcess(1)
}
