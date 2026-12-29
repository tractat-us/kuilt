package us.tractat.kuilt.wiredump

/**
 * Golden vectors that a test source registers with a comment line, `// wire vectors: <a name>`.
 *
 * Everything from there to `// end of wire vectors`, or to the next such line, or to the end of the file, is one group.
 * Its vectors are all its literals: the bytes, and just as well a decimal number, a short string or a name. No literal
 * of a release is ever edited, since an older member still sends it. More may be added, anywhere in the group, and a
 * group may move to another file. Its name is what it is found by.
 *
 * `// not wire vectors: <a reason>` starts a stretch of the same kind that is free to change. With it a source answers
 * [unregistered], which finds what looks like a vector and is in no group.
 */
internal class GoldenVectors(text: String) {
    val groups: Map<String, List<String>>

    /** False when the source has one of the lines, also one that says why it has no vectors. */
    val isUnmarked: Boolean

    /**
     * Every string of 16 hex digits or more that neither line covers. One of a few digits over and over is made up, and
     * a number alone does not tell: it may as well be a time.
     */
    val unregistered: List<String>

    /** What is wrong with the lines themselves. */
    val mistakes: List<String>

    init {
        val stretches = KotlinLiterals.stretches(text)
        isUnmarked = stretches.all { it.marker == null }
        groups = stretches.mapNotNull { stretch -> stretch.groupName()?.let { it to stretch.literals } }.toMap()
        unregistered = stretches.filter { it.marker == null || it.marker == END }.flatMap { it.strings }
            .filter { longHex.matches(it) && it.toSet().size > MADE_UP }
        mistakes = stretches.mapNotNull { it.marker }.filter { it.substringAfter(':', "-").isBlank() }.map { "\"// $it\" has no name or reason" } +
            stretches.mapNotNull { it.groupName() }.groupBy { it }.filterValues { it.size > 1 }.keys.map { "two groups are called \"$it\"" }
    }

    private fun KotlinLiterals.Stretch.groupName(): String? =
        marker?.takeIf { it.startsWith(GROUP) }?.removePrefix(GROUP)?.trim()

    companion object {
        const val GROUP = "wire vectors:"
        const val EXEMPT = "not wire vectors:"
        const val END = "end of wire vectors"

        private val testSource = Regex("""[^/]+/src/(\w*Test|test)/.*\.kt""")
        private val saysItHasSome = Regex("""Golden|Vectors|VectorBytes""")
        private const val MADE_UP = 3
        private val longHex = Regex("""[0-9a-fA-F]{16,}""")

        fun isTestSource(path: String): Boolean = testSource.matches(path)

        /** A file with this name says that it holds some, so it has to register them or say why not. */
        fun isNamedForThem(path: String): Boolean = saysItHasSome.containsMatchIn(path.substringAfterLast('/'))

        /** The literals of [released] that [now] no longer has, in that order. */
        fun lost(released: List<String>, now: List<String>): List<String> {
            var from = 0
            return released.filter { literal ->
                val at = now.subList(from, now.size).indexOf(literal)
                if (at >= 0) from += at + 1
                at < 0
            }
        }
    }
}

/** The literals of a Kotlin source, parted at the lines that [GoldenVectors] reads. */
internal object KotlinLiterals {

    /** The [marker] that starts it, without its slashes, and the [literals] up to the next. The first has no marker. */
    class Stretch(val marker: String?, val literals: List<String>, val strings: List<String>)

    private class Literal(val text: String, val isString: Boolean)

    // The order matters: a quote in a comment starts no string, and a digit in a name is no number.
    private val token = Regex(
        listOf(
            """//[^\n]*""",
            """/\*[\s\S]*?\*/""",
            "\"\"\"[\\s\\S]*?\"\"\"(?!\")",
            """"[^"\\\n]*+(?:\\.[^"\\\n]*+)*+"""",
            """'(?:\\[^'\n]+|[^'\\\n])'""",
            """[A-Za-z_]\w*""",
            """(?:(?<=[\s(\[,=])-)?(?:0[xX][0-9a-fA-F_]+|\d[\d_]*(?:\.\d[\d_]*)?(?:[eE][+-]?\d+)?)[uUlLfF]*""",
            """\S""",
        ).joinToString("|"),
    )
    private val marker = Regex("""//\s*(${GoldenVectors.GROUP}.*|${GoldenVectors.EXEMPT}.*|${GoldenVectors.END})""")
    private val isNumber = Regex("""-?\d.*""")
    private const val RAW = "\"\"\""
    private val words = setOf("true", "false", "null")

    fun stretches(text: String): List<Stretch> {
        val stretches = mutableListOf<Stretch>()
        var started: String? = null
        val tokens = mutableListOf<String>()
        fun close() {
            val literals = literalsOf(tokens)
            stretches += Stretch(started, literals.map { it.text }, literals.filter { it.isString }.map { it.text })
            tokens.clear()
        }
        token.findAll(text).map { it.value }.forEach { found ->
            when {
                found.startsWith("//") -> marker.matchEntire(found.trimEnd())?.let {
                    close()
                    started = it.groupValues[1]
                }
                found.startsWith("/*") -> Unit
                else -> tokens += found
            }
        }
        close()
        return stretches
    }

    /**
     * `"ab" + "cd"` is one string however it is broken over the lines. In a raw string each line stands for itself, so
     * that a file of vectors in one may get another line.
     */
    private fun literalsOf(tokens: List<String>): List<Literal> = buildList {
        var mayJoin = false
        tokens.forEachIndexed { index, token ->
            val literal = literal(token)
            when {
                token.startsWith(RAW) -> token.removeSurrounding(RAW).lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(Literal(it, isString = true)) }
                literal == null -> mayJoin = token == "+" && index > 0 && tokens[index - 1].startsWith('"')
                mayJoin && token.startsWith('"') -> add(Literal(removeLast().text + literal, isString = true))
                else -> add(Literal(literal, isString = token.startsWith('"')))
            }
            if (literal != null) mayJoin = false
        }
    }

    private fun literal(token: String): String? = when {
        token.startsWith('"') -> token.removeSurrounding("\"")
        token.startsWith('\'') && token.length > 1 -> token
        token in words -> token
        isNumber.matches(token) -> token.replace("_", "").lowercase().let { if ("0x" in it) it.trimEnd('u', 'l') else it.trimEnd('u', 'l', 'f') }
        else -> null
    }
}
