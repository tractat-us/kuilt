package us.tractat.kuilt.wiredump

/**
 * The bytes that a golden vector test holds. Those of the floor release are never edited, since they are what an older
 * member still sends. More may be added beside them.
 *
 * A vector is a string of 16 hex digits or more in a test file with `Vector` in its name, however it is broken over the
 * lines. In a generated `…VectorBytes.kt` it is every string, which there also says what the app reads.
 */
internal object GoldenVectors {
    private val file = Regex("""[^/]+/src/\w*[tT]est/.*Vector\w*\.kt""")
    private val joined = Regex("\"\\s*\\+\\s*\"")
    private val hex = Regex("\"([0-9a-f]{16,})\"")
    private val anyString = Regex("\"((?:[^\"\\\\\\n]|\\\\.)*)\"")

    fun isIn(path: String): Boolean = file.matches(path)

    fun of(path: String, text: String): Set<String> {
        val pattern = if (path.endsWith("VectorBytes.kt")) anyString else hex
        return pattern.findAll(text.replace(joined, "")).map { it.groupValues[1] }.toSet()
    }
}
