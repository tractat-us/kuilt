package us.tractat.kuilt.wiredump

import java.io.File

/**
 * Every committed dump and golden vector under [root], and the same at each release from the [floor] on.
 *
 * Not at the floor alone: a member on 0.8.1 sends what 0.8.1 added, and no less has to read it.
 */
internal class Repository(private val root: File, private val floor: Release) {
    private val git = Git(root)
    private val releases: List<Release> by lazy { git.releases() }

    /** The releases to compare with, oldest first. Empty while nobody has tagged the floor. */
    val compared: List<Release> by lazy { if (floor in releases) releases.filter { it >= floor } else emptyList() }

    fun problems(): List<String> {
        val modules = root.listFiles().orEmpty().filter { it.resolve("src").isDirectory }.sorted()
        val dumps = modules.associate { it.name to it.resolve("api/wire/${it.name}.wire") }.filterValues { it.exists() }
            .mapValues { (_, file) -> WireText.read(file.readText()) }
        check(dumps.isNotEmpty()) { "no wire formats under $root" }
        val vectors = modules.flatMap { it.resolve("src").walkTopDown() }
            .associateBy { it.relativeTo(root).invariantSeparatorsPath }
            .filterKeys(GoldenVectors::isTestSource).mapValues { (_, file) -> GoldenVectors(file.readText()) }
        val now = dumps.values.flatten()
        return missingFloor() + WireRules.wrongMarks(now) + wrongVectors(vectors, dumps) + sinceTheReleases(now, vectors.values)
    }

    /**
     * Without its tag there is no floor yet, or somebody mistyped it or raised it too early, and then nothing would be
     * compared any more and nobody told. A release that already had a floor tells the two apart.
     */
    private fun missingFloor(): List<String> {
        val newest = releases.lastOrNull() ?: return emptyList()
        if (floor in releases) return emptyList()
        val hadOne = git.files(newest, "gradle\\.properties").values.singleOrNull()?.lines()
            ?.firstOrNull { it.startsWith(FLOOR) }?.let { Release.parse(it.removePrefix(FLOOR)) }
        val tooLate = newest > floor || (hadOne != null && hadOne <= newest)
        return listOfNotNull(
            "kuiltFloor in gradle.properties is ${floor.tag}, which is no release here, and ${newest.tag} is one. Fetch the tags, or correct kuiltFloor. To raise the floor, release first."
                .takeIf { tooLate },
        )
    }

    /** A vector that no line registers could be edited unseen. A module that is outside the floor needs no lines. */
    private fun wrongVectors(vectors: Map<String, GoldenVectors>, dumps: Map<String, List<WireType>>): List<String> {
        val outside = dumps.filterValues { types -> types.all { it.mark == Mark.Outside } }.keys
        val inside = dumps.keys - outside + vectors.filterValues { it.groups.isNotEmpty() }.keys.map(::moduleOf)
        val unregistered = vectors.filterKeys { moduleOf(it) in inside }.mapNotNull { (path, found) ->
            val bare = found.groups.isEmpty() && found.isUnmarked && GoldenVectors.isNamedForThem(path)
            when {
                found.unregistered.isNotEmpty() -> "$path has a string that looks like a golden vector and is not registered: ${found.unregistered.first().take(SHOWN)}"
                bare -> "$path is named for golden vectors and registers none."
                else -> null
            }
        }.map { "$it Put \"// ${GoldenVectors.GROUP} <a name>\" above it, or \"// ${GoldenVectors.EXEMPT} <a reason>\"." }
        val twice = vectors.flatMap { (path, found) -> found.groups.keys.map { it to path } }.groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }.map { (name, paths) -> "Two groups of wire vectors are called \"$name\": ${paths.joinToString()}" }
        return vectors.flatMap { (path, found) -> found.mistakes.map { "$path: $it" } } + unregistered + twice
    }

    private fun sinceTheReleases(now: List<WireType>, vectors: Collection<GoldenVectors>): List<String> {
        val groups = vectors.flatMap { it.groups.entries }.associate { it.key to it.value }
        val said = mutableSetOf<String>()
        return compared.flatMap { release ->
            val dumps = git.files(release, "[^/]+/api/wire/[^/]+\\.wire").values.flatMap(WireText::read)
            check(dumps.isNotEmpty()) { "${release.tag} has no wire formats to compare with" }
            (WireRules.breaks(dumps, now) + editedVectors(release, groups)).filter(said::add).map { "Since ${release.tag}: $it" }
        }
    }

    private fun editedVectors(release: Release, now: Map<String, List<String>>): List<String> =
        git.kotlinWith(release, "// ${GoldenVectors.GROUP}").filterKeys(GoldenVectors::isTestSource).flatMap { (path, text) ->
            GoldenVectors(text).groups.flatMap { (name, literals) ->
                when (val kept = now[name]) {
                    null -> listOf("the wire vectors \"$name\" are gone. They were in $path.")
                    else -> GoldenVectors.lost(literals, kept).map { "the wire vectors \"$name\" have lost ${it.take(SHOWN)}. They may gain some and lose none." }
                }
            }
        }

    private fun moduleOf(path: String): String = path.substringBefore('/')

    private companion object {
        const val SHOWN = 60
        const val FLOOR = "kuiltFloor="
    }
}
