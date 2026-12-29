package us.tractat.kuilt.wiredump

import java.io.File

/** A release tag such as `v0.8.1`. */
internal data class Release(val major: Int, val minor: Int, val patch: Int) : Comparable<Release> {
    val tag: String get() = "v$major.$minor.$patch"

    override fun compareTo(other: Release): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    companion object {
        private val shape = Regex("""v?(\d+)\.(\d+)\.(\d+)""")

        fun parse(text: String): Release? = shape.matchEntire(text.trim())?.destructured?.let { (major, minor, patch) ->
            Release(major.toInt(), minor.toInt(), patch.toInt())
        }
    }
}

/** What the releases in a git checkout committed. */
internal class Git(private val root: File) {

    fun releases(): List<Release> = run("tag", "--list", "v*").lines().mapNotNull(Release::parse).sorted()

    /** Each file that [release] had at one of [paths], as git writes a path there, by its path. */
    fun files(release: Release, vararg paths: String): Map<String, String> =
        contents(release, run("ls-tree", "-r", "--name-only", release.tag).lines().filter { path -> paths.any { Regex(it).matches(path) } })

    /** The same for every Kotlin file that has [text] in it. */
    fun kotlinWith(release: Release, text: String): Map<String, String> =
        contents(release, run("grep", "-lF", "-e", text, release.tag, "--", "*.kt", fine = setOf(0, 1)).lines().filter { it.isNotBlank() }.map { it.substringAfter(':') })

    /** One process for all of them, since a process for each would take seconds for each release. */
    private fun contents(release: Release, paths: List<String>): Map<String, String> {
        if (paths.isEmpty()) return emptyMap()
        val answer = runForBytes(listOf("cat-file", "--batch"), input = paths.joinToString("") { "${release.tag}:$it\n" })
        var at = 0
        return paths.associateWith {
            val end = (at until answer.size).first { index -> answer[index] == NEWLINE }
            val size = answer.decodeToString(at, end).substringAfterLast(' ').toInt()
            at = end + 1 + size + 1
            answer.decodeToString(end + 1, end + 1 + size)
        }
    }

    private fun run(vararg arguments: String, fine: Set<Int> = setOf(0)): String =
        runForBytes(arguments.toList(), fine = fine).decodeToString()

    private fun runForBytes(arguments: List<String>, input: String = "", fine: Set<Int> = setOf(0)): ByteArray {
        val process = ProcessBuilder(listOf("git") + arguments).directory(root).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        process.outputStream.use { it.write(input.encodeToByteArray()) }
        val output = process.inputStream.readBytes()
        check(process.waitFor() in fine) { "git ${arguments.joinToString(" ")} failed" }
        return output
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}
